// AGY confirms delivery separately from the public reply. Reconnecting
// must work even when the desktop extension no longer accepts new messages.
pub(crate) mod control;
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
    page["desktopModel"] = snapshot["desktopModel"].take();
    page["inputRevision"] = json!(revision(&snapshot));
    page["historyPartial"] = json!(snapshot["historyPartial"] == true);
    Ok(page)
}

pub(crate) struct Link {
    ws: Socket,
    seq: u32,
    controls: bool,
}

impl Client {
    pub(super) async fn agy_page(&self, thread: &str) -> Result<Value> {
        let result = self.call(ROUTE, "thread/resume", params(thread)).await;
        if matches!(result, Err(DENIED)) {
            self.call("/gateway", "engines/list", json!({})).await?;
        }
        page(result?, thread)
    }

    async fn agy_link(&self, submission: Option<&Operation>) -> Result<Link> {
        if self.device["role"] != "operator" {
            return Err(NO_WRITE);
        }
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        let engine = catalog["engines"]
            .as_array()
            .and_then(|entries| {
                entries
                    .iter()
                    .find(|e| e["id"] == "agy" && e["protocol"] == "agent-v1")
            })
            .ok_or(NO_WRITE)?;
        let has = |cap: &str| {
            engine["capabilities"]
                .as_array()
                .is_some_and(|a| a.iter().any(|v| v == cap))
        };
        let live = engine["status"] == "online" && has("thread.watch");
        let controls = live && has("desktop.control");
        if let Some(s) = submission.and_then(|op| op.selection.as_ref()) {
            if !models::available(Engine::Agy, engine) {
                return Err("AGY 暂不支持选择模型，请刷新");
            }
            s.validate(Engine::Agy, &[])?;
        }
        if submission.is_some() && (!live || !has("message.submit")) {
            return Err(NO_WRITE);
        }
        if !has("message.receipt") {
            return Err("AGY 回执服务不可用");
        }
        let ws = timeout(DEADLINE, self.open(ROUTE))
            .await
            .map_err(|_| TIMEOUT)??;
        Ok(Link {
            ws,
            seq: 1,
            controls,
        })
    }

    pub(crate) async fn agy_prepare(
        &self,
        op: &mut Operation,
        expected: Option<&str>,
    ) -> Result<Link> {
        let mut link = self.agy_link(Some(op)).await?;
        let s = link.call("thread/resume", params(&op.thread)).await?;
        bind(op, expected, &s)?;
        Ok(link)
    }

    pub(crate) async fn agy_recover(
        &self,
        op: &Operation,
        events: &Channel<Value>,
        run: &mut control::Run<'_>,
    ) -> Result<Value> {
        self.agy_link(None).await?.follow(op, events, run).await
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

fn user_step(t: &Value) -> Option<(u64, &str)> {
    let step = t["id"]
        .as_str()?
        .strip_prefix("turn-")?
        .parse::<u64>()
        .ok()?;
    let u = &t["items"][0];
    if u["type"] != "userMessage" || u["id"] != format!("step-{step}") {
        return None;
    }
    Some((step, u["content"][0]["text"].as_str()?))
}

fn matches_turn(t: &Value, op: &Operation) -> bool {
    t["id"].as_str() == op.turn_id.as_deref()
        && user_step(t).is_some_and(|(_, text)| op.client_id.is_empty() || text == op.text)
}

// AGY indexes each injected instruction as a separate user step, even when
// execution continues in the same run. Never follow an unrelated newer turn.
fn current_run(rows: &[Value], op: &Operation, offered: &[String]) -> Option<usize> {
    // History is newest first. An offered step may not have been indexed yet.
    let index = rows.iter().position(|t| matches_turn(t, op))?;
    if index > offered.len() {
        return None;
    }
    let (mut at, _) = user_step(&rows[index])?;
    for (t, expected) in rows[..index].iter().rev().zip(offered) {
        let (step, text) = user_step(t)?;
        if step <= at || text != expected {
            return None;
        }
        at = step;
    }
    Some(index)
}

enum Update {
    Progress(Value, Option<String>),
    Complete(Value),
}

fn update(snapshot: Value, op: &Operation, confirmed: bool, offered: &[String]) -> Result<Update> {
    let hook = control::hook(&snapshot).map(String::from);
    let waiting = snapshot["desktopLive"]["waiting"] == true;
    let idle = snapshot["thread"]["status"]["type"] == "idle";
    let terminated = idle
        && snapshot["desktopLive"]["phase"] == "Stop"
        && snapshot["desktopLive"]["reason"] == "TERMINAL_CUSTOM_HOOK";
    let mut page = page(snapshot, &op.thread)?;
    let partial = page["historyPartial"] == true;
    let mut items = vec![];
    let observing = op.client_id.is_empty();
    let rows = page["data"].as_array().ok_or(UNKNOWN)?;
    let matched = current_run(rows, op, offered);
    let latest = matched.is_some();
    if observing && !latest && !partial {
        return Err("AGY 本轮已变化，请刷新会话");
    }
    if let Some(original) = rows.iter().find(|t| matches_turn(t, op)) {
        let scope = if let Some(index) = matched {
            &rows[..=index]
        } else {
            std::slice::from_ref(original)
        };
        let turn = &scope[0];
        for t in scope.iter().rev() {
            for i in t["items"].as_array().into_iter().flatten() {
                if i["type"] == "agentMessage" && i["text"].is_string() && i["id"].is_string() {
                    items.push(json!({"id":i["id"],"text":i["text"]}));
                } else if i["type"] == "userMessage" && t["id"] != original["id"] {
                    items.push(json!({"id":i["id"],"turn":t["id"],"user":true,"text":i["content"][0]["text"]}));
                }
            }
        }
        // A stopped run can have only its user step. For older stops the
        // gateway issues a writable revision only after checking its stop record.
        let stopped = latest
            && idle
            && (terminated
                || (turn["items"].as_array().is_some_and(|a| a.len() == 1)
                    && page["inputRevision"].is_string()));
        if confirmed
            && !partial
            && turn["status"] == "completed"
            && (turn["items"].as_array().is_some_and(|a| {
                a.iter()
                    .any(|i| i["type"] == "agentMessage" && i["text"].is_string())
            }) || stopped
                || (!latest && idle && page["inputRevision"].is_string())
                || observing)
        {
            if stopped {
                page["stoppedByHook"] = json!(true);
            }
            return Ok(Update::Complete(page));
        }
    }
    let event = json!({"type":"agy","turn":op.turn_id,"confirmed":confirmed,"partial":partial,
                "waiting":waiting,"items":items});
    Ok(Update::Progress(
        event,
        hook.filter(|_| matched == Some(offered.len())),
    ))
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
        run: &mut control::Run<'_>,
    ) -> Result<Value> {
        let result = self
            .call(
                "message/submit",
                op.with_model(json!({"threadId":op.thread,"clientId":op.client_id,
            "revision":op.revision,"text":op.text})),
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
        self.follow(op, events, run).await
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

    async fn follow(
        &mut self,
        op: &Operation,
        events: &Channel<Value>,
        run: &mut control::Run<'_>,
    ) -> Result<Value> {
        let mut confirmed = op.client_id.is_empty();
        let mut requests = run.subscribe();
        let mut slot = control::Slot::default();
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
            let (mut event, hook) = match update(snapshot, op, confirmed, &run.offered)? {
                Update::Complete(page) => return Ok(page),
                Update::Progress(event, hook) => (event, hook),
            };
            if self.controls {
                event["ticket"] = json!(slot.refresh(hook.as_deref()));
            }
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
            tokio::select! {
                changed = self.changed(&op.thread, if confirmed { 3 } else { 1 }) => changed?,
                Some(request) = requests.recv() => {
                    slot.send(self, op, request, run).await?;
                    progress = Instant::now();
                }
            }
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
            update(thread(), &op, true, &[]),
            Ok(Update::Complete(_))
        ));
        let Ok(Update::Progress(e, _)) = update(thread(), &op, false, &[]) else {
            panic!()
        };
        assert_eq!(e["items"][0]["text"], "answer");
        let mut s = thread();
        s["historyPartial"] = json!(true);
        assert!(matches!(
            update(s, &op, true, &[]),
            Ok(Update::Progress(..))
        ));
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
            assert!(matches!(
                update(s, &op, true, &[]),
                Ok(Update::Progress(..))
            ));
        }
        let mut s = thread();
        s["thread"]["id"] = json!("other");
        assert!(update(s, &op, true, &[]).is_err());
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

    fn running() -> Value {
        let mut s = thread();
        s["thread"]["status"]["type"] = json!("active");
        s["initialTurnsPage"]["data"][0]["status"] = json!("inProgress");
        s["desktopLive"] = json!({"key":"live","phase":"PreInvocation","waiting":false});
        s
    }

    #[test]
    fn hook_requires_an_active_complete_matching_snapshot() {
        let op = operation();
        let Ok(Update::Progress(_, Some(key))) = update(running(), &op, false, &[]) else {
            panic!()
        };
        assert_eq!(key, "live");
        for (pointer, v) in [
            ("/desktopLive", Value::Null),
            ("/desktopLive/waiting", json!(true)),
            ("/desktopLive/phase", json!("Stop")),
            ("/desktopQueue", json!(false)),
            ("/thread/status/type", json!("idle")),
            (
                "/initialTurnsPage/data/0/items/0/content/0/text",
                json!("other"),
            ),
        ] {
            let mut s = running();
            *s.pointer_mut(pointer).unwrap() = v;
            assert!(matches!(
                update(s, &op, false, &[]),
                Ok(Update::Progress(_, None))
            ));
        }
        let mut s = running();
        s["historyPartial"] = json!(true);
        assert!(matches!(
            update(s, &op, false, &[]),
            Ok(Update::Progress(_, None))
        ));
    }

    #[test]
    fn injected_step_is_followed_only_after_an_exact_offer() {
        let mut op = operation();
        let mut s = running();
        let rows = s["initialTurnsPage"]["data"].as_array_mut().unwrap();
        rows[0]["status"] = json!("completed");
        rows.insert(
            0,
            json!({"id":"turn-7","status":"inProgress","items":[
                {"type":"userMessage","id":"step-7","content":[{"text":"follow"}]},
                {"type":"agentMessage","id":"step-8","text":"second"}
            ]}),
        );
        let offered = ["follow".into()];
        assert_eq!(current_run(rows, &op, &[]), None);
        assert_eq!(current_run(rows, &op, &["other".into()]), None);
        assert_eq!(current_run(rows, &op, &offered), Some(1));
        let Ok(Update::Progress(event, Some(_))) = update(s.clone(), &op, true, &offered) else {
            panic!()
        };
        assert_eq!(
            event["items"][1],
            json!({"user":true,"id":"step-7","turn":"turn-7","text":"follow"})
        );
        assert_eq!(event["items"][2]["text"], "second");
        // While a second injection is being indexed, keep the first one
        // visible but do not let the old control key escape to the webview.
        let Ok(Update::Progress(lag, None)) =
            update(s.clone(), &op, true, &["follow".into(), "again".into()])
        else {
            panic!()
        };
        assert_eq!(lag["items"], event["items"]);
        op.client_id.clear();
        op.text.clear();
        assert!(update(s.clone(), &op, true, &[]).is_err());
        assert!(matches!(
            update(s, &op, true, &offered),
            Ok(Update::Progress(_, Some(_)))
        ));
    }

    #[test]
    fn empty_reply_requires_stop_evidence_and_delivery_confirmation() {
        let mut s = thread();
        s["initialTurnsPage"]["data"][0]["items"]
            .as_array_mut()
            .unwrap()
            .pop();
        let op = operation();
        let Ok(Update::Complete(p)) = update(s.clone(), &op, true, &[]) else {
            panic!()
        };
        assert_eq!(p["stoppedByHook"], true);
        s["inputRevision"] = Value::Null;
        assert!(matches!(
            update(s.clone(), &op, true, &[]),
            Ok(Update::Progress(..))
        ));
        s["desktopLive"] = json!({"phase":"Stop","reason":"TERMINAL_CUSTOM_HOOK"});
        assert!(matches!(
            update(s.clone(), &op, false, &[]),
            Ok(Update::Progress(..))
        ));
        let Ok(Update::Complete(p)) = update(s, &op, true, &[]) else {
            panic!()
        };
        assert_eq!(p["stoppedByHook"], true);
    }
}
