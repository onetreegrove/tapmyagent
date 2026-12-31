// Use an independent socket: queue edits must not steal events from the
// running turn, consume its journal, or carry model/permission overrides.
use super::*;
use std::collections::HashSet;

const STALE: &str = "会话或队列已变化，请刷新后核对";
const UNKNOWN_QUEUE: &str = "队列操作结果未知，请同步核对，不会自动重发";
const INVALID: &str = "无法读取完整队列，请刷新或检查 Codex 版本";

#[derive(Deserialize)]
#[serde(
    tag = "kind",
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
pub(crate) enum QueueAction {
    Sync {
        check: Option<String>,
    },
    Add {
        turn: String,
        client_id: String,
        text: String,
    },
    Delete {
        id: String,
        client_id: String,
        text: Option<String>,
    },
}

fn valid(s: &str) -> bool {
    !s.trim().is_empty() && s.len() <= 128 && crate::connection::project::clean(s)
}

fn entry(row: &Value) -> Result<Value> {
    let id = row["id"].as_str().filter(|s| valid(s)).ok_or(INVALID)?;
    let client = row["clientUserMessageId"]
        .as_str()
        .filter(|s| valid(s))
        .ok_or(INVALID)?;
    let input = row["input"]
        .as_array()
        .filter(|v| !v.is_empty())
        .ok_or(INVALID)?;
    // Never silently convert attachments, mentions or rich text to plain text.
    let text = if input.len() == 1
        && input[0]["type"] == "text"
        && (input[0]["text_elements"].is_null() || input[0]["text_elements"] == json!([]))
    {
        input[0]["text"]
            .as_str()
            .filter(|s| Operation::valid_text(s))
    } else {
        None
    };
    Ok(json!({"id":id,"clientId":client,"text":text}))
}

async fn list(ws: &mut Socket, thread: &str, seq: &mut u32) -> Result<Vec<Value>> {
    let mut params = json!({"threadId":thread,"limit":100});
    let mut entries = Vec::new();
    let mut ids = HashSet::new();
    let mut cursors = HashSet::new();
    loop {
        *seq += 1;
        let page = rpc(ws, *seq, "thread/queue/list", params.clone()).await?;
        for row in page["data"].as_array().ok_or(INVALID)? {
            let e = entry(row)?;
            if !ids.insert(e["id"].as_str().unwrap().to_owned()) {
                return Err(STALE);
            }
            entries.push(e);
        }
        if page["nextCursor"].is_null() {
            return Ok(entries);
        }
        let cursor = page["nextCursor"]
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or(INVALID)?;
        if !cursors.insert(cursor.to_owned()) {
            return Err(INVALID);
        }
        params["cursor"] = json!(cursor);
    }
}

fn delivery(page: &Value, client: &str) -> Option<&'static str> {
    let turn = page["data"].as_array()?.iter().find(|t| {
        t["items"].as_array().is_some_and(|items| {
            items
                .iter()
                .any(|i| i["type"] == "userMessage" && i["clientId"] == client)
        })
    })?;
    match turn["status"].as_str()? {
        "inProgress" => Some("running"),
        "completed" | "failed" | "interrupted" => Some("ended"),
        _ => None,
    }
}

impl Client {
    pub(crate) async fn queue(&self, thread: &str, action: QueueAction) -> Result<Value> {
        if !valid(thread) {
            return Err(STALE);
        }
        self.codex_engine().await?;
        if !matches!(action, QueueAction::Sync { .. }) {
            self.lookup_thread(thread, false).await?;
        }
        let (mut ws, entries, seq, history) = timeout(DEADLINE, async {
            let mut ws = self.open(ROUTE).await?;
            let mut seq = 1;
            let entries = list(&mut ws, thread, &mut seq).await?;
            let history = rpc(
                &mut ws,
                seq + 1,
                "thread/turns/list",
                json!({
                "threadId":thread,"limit":20,"sortDirection":"desc","itemsView":"summary"}),
            )
            .await?;
            if !history["data"].is_array() {
                return Err(INVALID);
            }
            Ok((ws, entries, seq + 2, history))
        })
        .await
        .map_err(|_| TIMEOUT)??;
        let last = &history["data"][0];
        let active = last["id"]
            .as_str()
            .filter(|s| valid(s) && last["status"] == "inProgress");
        let (method, params) = match &action {
            QueueAction::Sync { check } => {
                let state = check.as_ref().and_then(|key| delivery(&history, key));
                return Ok(json!({"entries":entries,"active":active,"state":state}));
            }
            QueueAction::Add {
                turn,
                client_id,
                text,
            } => {
                if active != Some(turn.as_str())
                    || uuid::Uuid::parse_str(client_id).is_err()
                    || !Operation::valid_text(text)
                    || text.contains('\0')
                    || entries.iter().any(|e| e["clientId"] == *client_id)
                    || delivery(&history, client_id).is_some()
                {
                    return Err(STALE);
                }
                (
                    "thread/queue/add",
                    json!({"threadId":thread,"clientUserMessageId":client_id,
                    "input":[{"type":"text","text":text}]}),
                )
            }
            QueueAction::Delete {
                id,
                client_id,
                text,
            } => {
                if !entries.iter().any(|e| {
                    e["id"] == *id && e["clientId"] == *client_id && e["text"] == json!(text)
                }) {
                    return Err(STALE);
                }
                (
                    "thread/queue/delete",
                    json!({"threadId":thread,"queuedSubmissionId":id}),
                )
            }
        };
        let reply = match timeout(DEADLINE, rpc(&mut ws, seq, method, params)).await {
            Ok(Ok(v)) => v,
            Ok(Err(REJECTED)) => return Err("Codex 拒绝队列操作，请同步后检查"),
            Ok(Err(REVOKED)) => return Err(REVOKED),
            _ => return Err(UNKNOWN_QUEUE),
        };
        match action {
            QueueAction::Add {
                client_id, text, ..
            } => {
                let item = entry(&reply["queuedSubmission"]).map_err(|_| UNKNOWN_QUEUE)?;
                if item["clientId"] != client_id || item["text"] != text {
                    return Err(UNKNOWN_QUEUE);
                }
                Ok(item)
            }
            QueueAction::Delete { .. } if reply["deleted"] == true => Ok(Value::Null),
            QueueAction::Delete { .. } if reply["deleted"] == false => Err(STALE),
            _ => Err(UNKNOWN_QUEUE),
        }
    }
}

#[tauri::command]
pub(crate) async fn thread_queue(
    state: tauri::State<'_, crate::Session>,
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: String,
    thread: String,
    action: QueueAction,
) -> std::result::Result<Value, Value> {
    let _gate = writer
        .gate
        .try_read()
        .map_err(|_| read_failure("正在切换网关"))?;
    let _write = if matches!(action, QueueAction::Sync { .. }) {
        None
    } else {
        Some(
            writer
                .queue
                .try_lock()
                .map_err(|_| read_failure("正在处理队列"))?,
        )
    };
    let client = state.lock().await.client(&profile).map_err(read_failure)?;
    client.queue(&thread, action).await.map_err(|e| {
        if e == UNKNOWN_QUEUE {
            json!({"kind":"unknown","message":e})
        } else {
            read_failure(e)
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queue_preserves_rich_input_and_matches_only_user_client_ids() {
        let mut row = json!({"id":"a","clientUserMessageId":"x","input":[{"type":"text","text":"hi","text_elements":[]}]});
        assert_eq!(entry(&row).unwrap()["text"], "hi");
        row["input"][0]["text_elements"] = json!([{"placeholder":"a"}]);
        assert!(entry(&row).unwrap()["text"].is_null());
        row["input"] = json!([{"type":"image"}]);
        assert!(entry(&row).unwrap()["text"].is_null());
        row["id"] = json!("");
        assert!(entry(&row).is_err());
        let mut page = json!({"data":[{"status":"inProgress","items":[{"type":"agentMessage","clientId":"x"},{"type":"userMessage","clientId":"y"}]}]});
        assert_eq!(delivery(&page, "x"), None);
        assert_eq!(delivery(&page, "y"), Some("running"));
        page["data"][0]["status"] = json!("interrupted");
        assert_eq!(delivery(&page, "y"), Some("ended"));
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_queue() {
        use QueueAction::*;
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut c = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        let t = "queue-source";
        let key = uuid::Uuid::new_v4().to_string();
        let add = |turn: &str, text: &str| Add {
            turn: turn.into(),
            client_id: key.clone(),
            text: text.into(),
        };
        let delete = |text: &str| Delete {
            id: "row-1".into(),
            client_id: key.clone(),
            text: Some(text.into()),
        };
        let sync = || Sync {
            check: Some(key.clone()),
        };
        assert!(c.queue(t, add("live", "second")).await.is_err());
        c.device["role"] = json!("operator");
        assert_eq!(c.queue(t, add("expired", "second")).await, Err(STALE));
        assert_eq!(
            c.queue(t, add("live", "second")).await.unwrap()["id"],
            "row-1"
        );
        assert_eq!(c.queue(t, add("live", "second")).await, Err(STALE));
        let view = c.queue(t, sync()).await.unwrap();
        assert_eq!(view["active"], "live");
        assert_eq!(view["entries"][0]["text"], "first");
        assert_eq!(view["entries"][1]["text"], "second");
        assert_eq!(c.queue(t, delete("changed")).await, Err(STALE));
        c.queue(t, delete("second")).await.unwrap();
        assert_eq!(c.queue(t, delete("second")).await, Err(STALE));
        assert_eq!(c.queue(t, add("live", "lost")).await, Err(UNKNOWN_QUEUE));
        assert_eq!(
            c.queue(t, sync()).await.unwrap()["entries"][1]["clientId"],
            key
        );
    }
}
