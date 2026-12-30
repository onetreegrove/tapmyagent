// AGY confirms delivery separately from the public reply. Reconnecting
// must work even when the desktop extension no longer accepts new messages.
use super::*;
use tauri::ipc::Channel;
use tokio::time::Instant;

const ROUTE: &str = "/engines/agy";
const DEADLINE: Duration = Duration::from_secs(20);
const NO_WRITE: &str = "AGY 暂不可续聊，请检查 Mac 扩展和会话状态";
const UNKNOWN: &str = "尚未确认 AGY 回执或完整回复";
pub(crate) const CONFLICT: &str = "会话版本已变化，请刷新后核对草稿";
pub(crate) const BUSY: &str = "AGY 仍有待核对的消息，请先在 Mac 查看";
pub(crate) const OFFLINE: &str = "AGY 桌面离线，消息未提交";
pub(crate) const CANCELLED: &str = "网关已取消本次提交，请先核对原会话";

fn params(thread: &str) -> Value {
    json!({"threadId":thread,"initialTurnsPage":{"limit":20,"itemsView":"summary","sortDirection":"desc"}})
}

fn revision(snapshot: &Value) -> Option<&str> {
    let t = &snapshot["thread"];
    if t["status"]["type"] != "idle"
        || t["canAcceptDirectInput"] != true
        || snapshot["historyPartial"] == true
        || snapshot["desktopQueue"] != true
    {
        return None;
    }
    snapshot["inputRevision"].as_str().filter(|r| hex(r, 64))
}

fn page(mut snapshot: Value, thread: &str) -> Result<Value> {
    if snapshot["thread"]["id"] != thread || !snapshot["initialTurnsPage"]["data"].is_array() {
        return Err("AGY 返回的会话或历史无效");
    }
    let mut page = snapshot["initialTurnsPage"].take();
    page["inputRevision"] = json!(revision(&snapshot));
    page["historyPartial"] = json!(snapshot["historyPartial"] == true);
    Ok(page)
}

pub(crate) struct Link {
    ws: Socket,
    seq: u32,
}

impl Client {
    pub(super) async fn agy_page(&self, thread: &str) -> Result<Value> {
        let result = self.call(ROUTE, "thread/resume", params(thread)).await;
        if matches!(result, Err(DENIED)) {
            self.call("/gateway", "engines/list", json!({})).await?;
        }
        page(result?, thread)
    }

    async fn agy_link(&self, writing: bool) -> Result<Link> {
        if self.device["role"] != "operator" {
            return Err(NO_WRITE);
        }
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        let capable = catalog["engines"].as_array().is_some_and(|entries| {
            entries.iter().any(|e| {
                let has = |cap: &str| {
                    e["capabilities"]
                        .as_array()
                        .is_some_and(|a| a.iter().any(|v| v == cap))
                };
                e["id"] == "agy"
                    && e["protocol"] == "agent-v1"
                    && has("message.receipt")
                    && (!writing
                        || (e["status"] == "online"
                            && has("message.submit")
                            && has("thread.watch")))
            })
        });
        if !capable {
            return Err(if writing {
                NO_WRITE
            } else {
                "AGY 回执服务不可用"
            });
        }
        let ws = timeout(DEADLINE, self.open(ROUTE))
            .await
            .map_err(|_| TIMEOUT)??;
        Ok(Link { ws, seq: 1 })
    }

    pub(crate) async fn agy_prepare(
        &self,
        op: &mut Operation,
        expected: Option<&str>,
    ) -> Result<Link> {
        let mut link = self.agy_link(true).await?;
        let s = link.call("thread/resume", params(&op.thread)).await?;
        bind(op, expected, &s)?;
        Ok(link)
    }

    pub(crate) async fn agy_recover(
        &self,
        op: &Operation,
        events: &Channel<Value>,
    ) -> Result<Value> {
        self.agy_link(false).await?.follow(op, events).await
    }
}

fn bind(op: &mut Operation, expected: Option<&str>, s: &Value) -> Result<()> {
    let rev = revision(s).ok_or(NO_WRITE)?;
    if s["thread"]["id"] != op.thread || Some(rev) != expected {
        return Err(CONFLICT);
    }
    // The gateway verifies the user's appended step at the old stepCount.
    let step = s["thread"]["stepCount"]
        .as_u64()
        .filter(|n| *n > 0)
        .ok_or(NO_WRITE)?;
    op.turn_id = Some(format!("turn-{step}"));
    op.revision = Some(rev.into());
    Ok(())
}

fn receipt(v: &Value) -> Result<bool> {
    match v["status"].as_str() {
        Some("confirmed") => Ok(true),
        Some("sending" | "submitted" | "unknown") => Ok(false),
        Some("conflict") => Err(CONFLICT),
        Some("cancelled") => Err(CANCELLED),
        Some("busy") => Err(BUSY),
        Some("offline") => Err(OFFLINE),
        _ => Err(UNKNOWN),
    }
}

fn matching<'a>(page: &'a Value, op: &Operation) -> Option<&'a Value> {
    let id = op.turn_id.as_deref()?;
    let step = id.strip_prefix("turn-")?;
    page["data"].as_array()?.iter().find(|t| {
        let u = &t["items"][0];
        t["id"] == id
            && u["type"] == "userMessage"
            && u["id"] == format!("step-{step}")
            && u["content"][0]["text"] == op.text
    })
}

enum Update {
    Progress(Value),
    Complete(Value),
}

fn update(snapshot: Value, op: &Operation, confirmed: bool) -> Result<Update> {
    let waiting = snapshot["desktopLive"]["waiting"] == true;
    let page = page(snapshot, &op.thread)?;
    let partial = page["historyPartial"] == true;
    let mut items = vec![];
    if let Some(turn) = matching(&page, op) {
        items = turn["items"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|i| i["type"] == "agentMessage" && i["text"].is_string() && i["id"].is_string())
            .map(|i| json!({"id":i["id"],"text":i["text"]}))
            .collect();
        if confirmed && !partial && turn["status"] == "completed" && !items.is_empty() {
            return Ok(Update::Complete(page));
        }
    }
    let event = json!({"type":"agy","turn":op.turn_id,"confirmed":confirmed,"partial":partial,
                "waiting":waiting,"items":items});
    Ok(Update::Progress(event))
}

impl Link {
    async fn call(&mut self, method: &str, body: Value) -> Result<Value> {
        self.seq += 1;
        timeout(DEADLINE, rpc(&mut self.ws, self.seq, method, body))
            .await
            .map_err(|_| TIMEOUT)?
    }

    pub(crate) async fn submit(
        &mut self,
        op: &Operation,
        events: &Channel<Value>,
    ) -> Result<Value> {
        let result = self
            .call(
                "message/submit",
                json!({"threadId":op.thread,"clientId":op.client_id,
            "revision":op.revision,"text":op.text}),
            )
            .await;
        // A lost or malformed acknowledgement is not proof of non-delivery.
        match result {
            Ok(v) => {
                receipt(&v)?;
            }
            Err(REJECTED) => {}
            Err(e) => return Err(e),
        }
        self.follow(op, events).await
    }

    async fn changed(&mut self, thread: &str, wait: u64) -> Result<()> {
        let listen = async {
            loop {
                let v = next_json(&mut self.ws).await?;
                if v["method"] == "thread/changed" && v["params"]["threadId"] == thread {
                    return Ok(());
                }
            }
        };
        // Some gateways only notify on changes to indexed history. A bounded
        // refresh also covers notifications racing a response or missed in flight.
        timeout(Duration::from_secs(wait), listen)
            .await
            .unwrap_or(Ok(()))
    }

    async fn follow(&mut self, op: &Operation, events: &Channel<Value>) -> Result<Value> {
        let mut confirmed = false;
        let mut last = Value::Null;
        let mut progress = Instant::now();
        loop {
            if !confirmed {
                let r = self
                    .call(
                        "message/receipt",
                        json!({"threadId":op.thread,"clientId":op.client_id}),
                    )
                    .await?;
                confirmed = receipt(&r)?;
            }
            let snapshot = self.call("thread/resume", params(&op.thread)).await?;
            let event = match update(snapshot, op, confirmed)? {
                Update::Complete(page) => return Ok(page),
                Update::Progress(event) => event,
            };
            if event != last {
                last = event;
                progress = Instant::now();
                let _ = events.send(last.clone());
            }
            // Desktop indexing can lag behind an entire reply. Measure
            // inactivity, not the total duration of a growing response.
            let limit = if !confirmed && last["items"].as_array().is_some_and(Vec::is_empty) {
                45
            } else {
                120
            };
            if progress.elapsed() > Duration::from_secs(limit) {
                return Err(UNKNOWN);
            }
            self.changed(&op.thread, if confirmed { 3 } else { 1 })
                .await?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn thread() -> Value {
        json!({
            "thread":{"id":"a","status":{"type":"idle"},"stepCount":4,"canAcceptDirectInput":true},
            "desktopQueue":true, "inputRevision":"a".repeat(64),
            "initialTurnsPage":{"data":[{"id":"turn-4","status":"completed","items":[
                {"type":"userMessage","id":"step-4","content":[{"text":"repeat"}]},
                {"type":"agentMessage","id":"step-5","text":"answer"}
            ]}]}
        })
    }

    fn operation() -> Operation {
        let mut op = Operation::new(Engine::Agy, "a".into(), "repeat".into()).unwrap();
        bind(&mut op, Some(&"a".repeat(64)), &thread()).unwrap();
        op
    }

    #[test]
    fn stale_or_ineligible_snapshots_cannot_submit() {
        let mut op = operation();
        assert_eq!(
            bind(&mut op, Some(&"b".repeat(64)), &thread()),
            Err(CONFLICT)
        );
        for (pointer, value) in [
            ("/thread/id", json!("other")),
            ("/thread/status/type", json!("active")),
            ("/desktopQueue", json!(false)),
            ("/thread/canAcceptDirectInput", json!(false)),
            ("/thread/stepCount", json!(0)),
            ("/inputRevision", json!("invalid")),
        ] {
            let mut s = thread();
            *s.pointer_mut(pointer).unwrap() = value;
            assert!(bind(&mut op, Some(&"a".repeat(64)), &s).is_err());
        }
        assert!(Operation::new(Engine::Agy, "a".into(), "中".repeat(2731)).is_err());
    }

    #[test]
    fn receipt_and_complete_matching_history_are_both_required() {
        let op = operation();
        assert!(matches!(
            update(thread(), &op, true),
            Ok(Update::Complete(_))
        ));
        let Ok(Update::Progress(e)) = update(thread(), &op, false) else {
            panic!()
        };
        assert_eq!(e["items"][0]["text"], "answer");
        let mut s = thread();
        s["historyPartial"] = json!(true);
        assert!(matches!(update(s, &op, true), Ok(Update::Progress(_))));
        for (pointer, value) in [
            ("/initialTurnsPage/data/0/status", json!("inProgress")),
            ("/initialTurnsPage/data/0/id", json!("turn-6")),
            ("/initialTurnsPage/data/0/items/0/id", json!("step-2")),
            (
                "/initialTurnsPage/data/0/items/0/content/0/text",
                json!("unrelated"),
            ),
            ("/initialTurnsPage/data/0/items/1/type", json!("private")),
        ] {
            let mut s = thread();
            *s.pointer_mut(pointer).unwrap() = value;
            assert!(matches!(update(s, &op, true), Ok(Update::Progress(_))));
        }
        let mut s = thread();
        s["thread"]["id"] = json!("other");
        assert!(update(s, &op, true).is_err());
    }

    #[test]
    fn pending_receipts_never_imply_success_or_resubmit() {
        for status in ["sending", "submitted", "unknown"] {
            assert_eq!(receipt(&json!({"status":status})), Ok(false));
        }
        assert_eq!(receipt(&json!({"status":"confirmed"})), Ok(true));
        assert_eq!(receipt(&json!({})), Err(UNKNOWN));
        for (status, error) in [
            ("conflict", CONFLICT),
            ("cancelled", CANCELLED),
            ("offline", OFFLINE),
            ("busy", BUSY),
        ] {
            assert_eq!(receipt(&json!({"status":status})), Err(error));
        }
    }

    #[test]
    fn journal_identifies_engine_and_reads_legacy_codex_records() {
        let op = operation();
        let stored = serde_json::to_value(&op).unwrap();
        let restored: Operation = serde_json::from_value(stored).unwrap();
        assert!(restored.engine == Engine::Agy);
        assert_eq!(restored.client_id, op.client_id);
        assert_eq!(restored.revision, op.revision);
        assert_eq!(restored.turn_id.as_deref(), Some("turn-4"));
        let old: Operation =
            serde_json::from_value(json!({"thread":"a","clientId":"c","text":"x"})).unwrap();
        assert!(old.engine == Engine::Codex);
    }
}
