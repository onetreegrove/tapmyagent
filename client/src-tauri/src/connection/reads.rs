// Only allowlisted read RPCs may use these sockets. Subscriptions, diagnostics, pairing
// and writes always use their own connections, even when the route matches.
use super::*;
use std::{collections::HashMap, sync::Mutex};
use tokio::time::Instant;

const IDLE: Duration = Duration::from_secs(30);
struct Idle {
    socket: Socket,
    next: u32,
    since: Instant,
}

#[derive(Default)]
pub(super) struct Reads(Mutex<HashMap<&'static str, Idle>>);

impl Reads {
    fn take(&self, route: &str) -> Option<Idle> {
        self.0
            .lock()
            .unwrap()
            .remove(route)
            .filter(|s| s.since.elapsed() < IDLE)
    }

    fn park(self: &Arc<Self>, route: &'static str, socket: Socket, next: u32) {
        let since = Instant::now();
        self.0.lock().unwrap().insert(
            route,
            Idle {
                socket,
                next,
                since,
            },
        );
        let pool = Arc::downgrade(self);
        tokio::spawn(async move {
            tokio::time::sleep_until(since + IDLE).await;
            if let Some(pool) = pool.upgrade() {
                let mut slots = pool.0.lock().unwrap();
                if slots.get(route).is_some_and(|s| s.since == since) {
                    slots.remove(route);
                }
            }
        });
    }
}

impl Client {
    pub(super) fn set_proxy(&mut self, proxy: Option<Arc<proxy::Proxy>>) {
        self.proxy = proxy;
        self.reads = Arc::default();
    }

    pub(super) async fn browse_rpc(
        &self,
        route: &str,
        method: &str,
        params: Value,
    ) -> Result<Value> {
        let route = match (route, method) {
            ("/gateway", "engines/list") => "/gateway",
            (
                "/engines/codex",
                "thread/list" | "thread/turns/list" | "fuzzyFileSearch" | "fs/readDirectory",
            ) => "/engines/codex",
            ("/engines/agy", "thread/list" | "thread/turns/list" | "input/paths") => "/engines/agy",
            _ => return self.call(route, method, params).await,
        };
        timeout(Duration::from_secs(20), async {
            // Never queue an interactive read behind another in-flight request.
            if let Some(mut idle) = self.reads.take(route) {
                let request = rpc(&mut idle.socket, idle.next, method, params.clone());
                // A Wi-Fi/mobile handoff can silently black-hole the old TCP
                // stream. Only safe reads get one fresh, authenticated attempt.
                match timeout(Duration::from_secs(5), request).await {
                    Ok(Err(INTERRUPTED)) | Err(_) => (),
                    Ok(Err(e)) => return Err(e),
                    Ok(Ok(value)) => {
                        if let Some(next) = idle.next.checked_add(1) {
                            self.reads.park(route, idle.socket, next);
                        }
                        return Ok(value);
                    }
                }
            }
            let mut socket = self.open(route).await?;
            let value = rpc(&mut socket, 2, method, params).await?;
            self.reads.park(route, socket, 3);
            Ok(value)
        })
        .await
        .map_err(|_| TIMEOUT)?
    }
}

#[cfg(test)]
impl Reads {
    pub(super) fn next_id(&self, route: &str) -> u32 {
        self.0.lock().unwrap()[route].next
    }
    pub(super) async fn disconnect(self: &Arc<Self>, route: &'static str) {
        let mut slot = self.take(route).unwrap();
        slot.socket.close(None).await.unwrap();
        self.park(route, slot.socket, slot.next);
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
