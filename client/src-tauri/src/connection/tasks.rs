// Read summary pages over one connection. Listing must never resume a thread
// or claim a server request. Only expose the fields used by the task picker.
use super::*;
use std::collections::HashSet;

const MAX_PAGES: u32 = 32;
const INVALID: &str = "任务列表分页无效";

#[derive(Default)]
struct Scan {
    cursors: HashSet<String>,
    ids: HashSet<String>,
    active: Vec<Value>,
}

impl Scan {
    fn add(&mut self, page: Value) -> Result<Option<String>> {
        for row in page["data"].as_array().ok_or(INVALID)? {
            let id = row["id"]
                .as_str()
                .filter(|v| !v.is_empty())
                .ok_or(INVALID)?;
            if row["status"]["type"] != "active" || !self.ids.insert(id.into()) {
                continue;
            }
            let flags: Vec<_> = row["status"]["activeFlags"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .filter(|v| matches!(*v, "waitingOnApproval" | "waitingOnUserInput"))
                .collect();
            self.active.push(json!({
                "id":id,"name":row["name"].as_str(),"preview":row["preview"].as_str(),"cwd":row["cwd"].as_str(),
                "status":{"type":"active","activeFlags":flags},"updatedAt":row["updatedAt"].as_i64()
            }));
        }
        if page["nextCursor"].is_null() {
            return Ok(None);
        }
        let cursor = page["nextCursor"]
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or(INVALID)?;
        if !self.cursors.insert(cursor.into()) {
            return Err(INVALID);
        }
        Ok(Some(cursor.into()))
    }
}

impl Client {
    pub(crate) async fn tasks(&self, engine: Engine) -> Result<Value> {
        let route = match engine {
            Engine::Codex if self.device["role"] == "operator" => "/engines/codex",
            Engine::Codex => return Err(DENIED),
            Engine::Agy => "/engines/agy",
        };
        let scan = async {
            let mut ws = self.open(route).await?;
            let mut scan = Scan::default();
            let mut params = json!({"limit":100,"archived":false});
            for index in 0..MAX_PAGES {
                let page = rpc(&mut ws, index + 2, "thread/list", params.clone()).await?;
                let Some(cursor) = scan.add(page)? else {
                    return Ok(json!({"data":scan.active,"partial":false}));
                };
                params["cursor"] = json!(cursor);
            }
            Ok(json!({"data":scan.active,"partial":true}))
        };
        let result = timeout(Duration::from_secs(20), scan)
            .await
            .map_err(|_| TIMEOUT)?;
        if matches!(result, Err(DENIED)) {
            self.call("/gateway", "engines/list", json!({})).await?;
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn later_pages_keep_waiting_flags_without_turns_or_duplicates() {
        let mut scan = Scan::default();
        let first = json!({"data":[{"id":"idle","status":{"type":"idle"}}],"nextCursor":"next"});
        assert_eq!(scan.add(first.clone()).unwrap().as_deref(), Some("next"));
        let t = json!({"id":"a","turns":["private"],"status":{"type":"active","activeFlags":["waitingOnApproval"]}});
        assert!(scan.add(json!({"data":[t,t]})).unwrap().is_none());
        assert_eq!(scan.active.len(), 1);
        assert!(scan.active[0].get("turns").is_none());
        assert_eq!(
            scan.active[0]["status"]["activeFlags"][0],
            "waitingOnApproval"
        );
        assert_eq!(scan.add(first), Err(INVALID));
    }
}

// A notification is a navigation hint, not a source of authorization,
// task state, or a reusable approval. Query the selected gateway again.
#[tauri::command]
pub(crate) async fn alert_thread(
    state: tauri::State<'_, crate::Session>,
    profile: String,
    engine: Engine,
    thread: String,
) -> std::result::Result<Value, Value> {
    let client = state.lock().await.client(&profile).map_err(read_failure)?;
    if !client.saved
        || client.device["role"] != "operator"
        || thread.trim().is_empty()
        || thread.len() > 128
    {
        return Err(read_failure(DENIED));
    }
    let route = match engine {
        Engine::Codex => "/engines/codex",
        Engine::Agy => "/engines/agy",
    };
    let result = client
        .call(
            route,
            "thread/list",
            json!({"archived":false,"includedThreadIds":[thread],"limit":1}),
        )
        .await
        .map_err(read_failure)?;
    let row = result["data"]
        .as_array()
        .and_then(|a| {
            a.iter()
                .find(|v| v["id"] == thread && v["archived"] != true)
        })
        .ok_or_else(|| read_failure("任务已归档或无法访问，请在会话列表核对"))?;
    Ok(
        json!({"id":thread,"name":row["name"],"preview":row["preview"],"cwd":row["cwd"],"status":row["status"],"canAcceptDirectInput":row["canAcceptDirectInput"]}),
    )
}
