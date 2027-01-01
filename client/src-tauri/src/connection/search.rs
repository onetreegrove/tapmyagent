// Each query owns its activity/search cursor. Dropping the dialog stops
// outstanding engine reads, including a slow page of public message text.
use super::*;
use tauri::ipc::Channel;
use tokio::sync::watch;

#[derive(Default)]
pub(crate) struct Searches(watch::Sender<Option<String>>);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Query {
    key: String,
    engines: Vec<Engine>,
    query: String,
    text: bool,
    running: bool,
    archived: bool,
}

const INVALID: &str = "搜索响应无效，请重新搜索";

impl Client {
    pub(super) async fn search_engine(
        &self,
        engine: Engine,
        q: &Query,
        events: &Channel<Value>,
    ) -> Result<()> {
        let route = match engine {
            Engine::Codex if self.device["role"] == "operator" => "/engines/codex",
            Engine::Codex => return Err(DENIED),
            Engine::Agy => "/engines/agy",
        };
        // The gateway keeps just one scan cursor per peer, and serializes
        // scan batches with file reads. Isolate it for the life of this search.
        let socket = timeout(Duration::from_secs(20), self.dial(route, false))
            .await
            .map_err(|_| TIMEOUT)?;
        if matches!(socket, Err(DENIED)) {
            self.call("/gateway", "engines/list", json!({})).await?;
        }
        let mut ws = Socket::isolated(socket?);
        let mut params =
            json!({"query":q.query.trim(),"text":q.text,"archived":q.archived,"running":q.running});
        let mut seen = std::collections::HashSet::new();
        loop {
            let page = timeout(
                Duration::from_secs(50),
                ws.request("activity/search", params),
            )
            .await
            .map_err(|_| TIMEOUT)??;
            let mut hits = Vec::new();
            for row in page["data"].as_array().ok_or(INVALID)? {
                hits.push(
                    json!({"id":row["id"].as_str().ok_or(INVALID)?,"title":row["title"].as_str(),
                "project":row["project"].as_str(),"turnId":row["turnId"].as_str(),
                "itemId":row["itemId"].as_str(),"snippet":row["snippet"].as_str()}),
                );
            }
            events.send(json!({"engine":engine,"hits":hits,"checked":page["checked"].as_u64().ok_or(INVALID)?,
                "total":page["total"].as_u64().ok_or(INVALID)?,"skipped":page["skipped"].as_u64().unwrap_or_default()}))
                .map_err(|_| INTERRUPTED)?;
            if page["nextCursor"].is_null() {
                return Ok(());
            }
            let cursor = page["nextCursor"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or(INVALID)?;
            if !seen.insert(cursor.to_owned()) {
                return Err(INVALID);
            }
            params = json!({"cursor":cursor});
        }
    }
}

#[tauri::command]
pub(crate) fn stop_search(searches: tauri::State<'_, Searches>, key: String) {
    searches.0.send_if_modified(|active| {
        if active.as_ref() != Some(&key) {
            return false;
        }
        *active = None;
        true
    });
}

#[tauri::command]
pub(crate) async fn search_threads(
    state: tauri::State<'_, crate::Session>,
    searches: tauri::State<'_, Searches>,
    profile: String,
    request: Query,
    events: Channel<Value>,
) -> std::result::Result<(), Value> {
    if request.engines.is_empty()
        || request.engines.len() > 2
        || (request.engines.len() == 2 && request.engines[0] == request.engines[1])
        || request.key.is_empty()
        || request.query.encode_utf16().count() > 256
        || (request.text && request.query.trim().is_empty())
    {
        return Err(read_failure("请检查搜索条件"));
    }
    let client = state.lock().await.client(&profile).map_err(read_failure)?;
    searches.0.send_replace(Some(request.key.clone()));
    let mut cancel = searches.0.subscribe();
    if cancel.borrow().as_ref() != Some(&request.key) {
        return Ok(());
    }
    let (client, request, events) = (&client, &request, &events);
    let read = |&engine| async move {
        match client.search_engine(engine, request, events).await {
            Ok(()) => Ok(()),
            Err(REVOKED) => Err(read_failure(REVOKED)),
            Err(message) => {
                let _ = events.send(json!({"engine":engine,"problem":message}));
                Ok(())
            }
        }
    };
    tokio::select! {
        _=cancel.changed()=>Ok(()),
        result=futures_util::future::try_join_all(request.engines.iter().map(read))=>result.map(|_|())
    }
}
