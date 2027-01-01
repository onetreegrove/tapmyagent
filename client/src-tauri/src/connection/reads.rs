use super::*;

impl Client {
    pub(super) fn set_proxy(&mut self, proxy: Option<Arc<proxy::Proxy>>) {
        self.proxy = proxy;
        self.pool = Arc::default();
    }

    pub(super) async fn browse_rpc(
        &self,
        route: &str,
        method: &str,
        params: Value,
    ) -> Result<Value> {
        // Only repeat a stateless read on a lost peer. Never replay a write,
        // a connection-bound cursor or a rejected request.
        if !matches!(
            (route, method),
            ("/gateway", "engines/list")
                | (
                    "/engines/codex",
                    "thread/list"
                        | "thread/turns/list"
                        | "fuzzyFileSearch"
                        | "fs/readDirectory"
                        | "activity/file"
                )
                | (
                    "/engines/agy",
                    "thread/list" | "thread/turns/list" | "input/paths" | "fs/readFile"
                )
        ) {
            return self.call(route, method, params).await;
        }
        timeout(Duration::from_secs(20), async {
            match self.request(route, method, params.clone()).await {
                Err(INTERRUPTED) => self.request(route, method, params).await,
                result => result,
            }
        })
        .await
        .map_err(|_| TIMEOUT)?
    }
}

// Match timeline.ts::decode. Preserve item positions (part of message keys)
// and attachment types, but keep tool output and base64 out of the WebView.
pub(crate) fn timeline_page(mut page: Value) -> Value {
    if let Some(turns) = page["data"].as_array_mut() {
        for turn in turns {
            retain_fields(turn, &["id", "status", "items"]);
            if let Some(items) = turn.get_mut("items").and_then(Value::as_array_mut) {
                for item in items {
                    match item["type"].as_str() {
                        Some("userMessage") => {
                            retain_fields(item, &["id", "type", "clientId", "content"]);
                            if let Some(parts) =
                                item.get_mut("content").and_then(Value::as_array_mut)
                            {
                                for part in parts {
                                    retain_fields(part, &["type", "text"]);
                                }
                            }
                        }
                        Some("agentMessage") => retain_fields(item, &["id", "type", "text"]),
                        _ => *item = json!({}),
                    }
                }
            }
        }
    }
    page
}

fn retain_fields(value: &mut Value, fields: &[&str]) {
    if let Some(obj) = value.as_object_mut() {
        obj.retain(|key, _| fields.contains(&key.as_str()));
    }
}

#[test]
fn slim_history_preserves_positions_revisions_and_attachment_counts() {
    let large = "x".repeat(128 * 1024);
    let raw = json!({"nextCursor":"older","inputRevision":"r","data":[
        {"id":"t","status":"completed","items":[
            {"type":"userMessage","clientId":"c","content":[{"type":"text","text":"hello"},{"type":"image","url":large}]},
            {"type":"commandExecution","output":large},
            {"id":"a","type":"agentMessage","text":"done"}
        ]}
    ]});
    let slim = timeline_page(raw);
    assert!(slim.to_string().len() < 512);
    assert_eq!(slim["nextCursor"], "older");
    assert_eq!(slim["inputRevision"], "r");
    let items = &slim["data"][0]["items"];
    assert_eq!(items[0]["clientId"], "c");
    assert_eq!(
        items[0]["content"],
        json!([{"type":"text","text":"hello"},{"type":"image"}])
    );
    assert_eq!(items[1], json!({}));
    assert_eq!(
        items[2],
        json!({"id":"a","type":"agentMessage","text":"done"})
    );
}
