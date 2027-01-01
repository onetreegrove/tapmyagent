// Each interactive link follows one turn. Only start() creates a turn.
// Reconciliation uses server identities, never message text or timestamps.
pub(crate) mod commands;
mod create;
mod fork;
mod manage;
pub(crate) mod media;
mod permissions;
pub(crate) mod queue;
pub(crate) mod resources;
pub(crate) use create::{NewThread, CREATE_UNKNOWN};
pub(crate) use fork::{Fork, FORK_UNKNOWN};
pub(crate) use manage::Change;
pub(crate) use permissions::Permission;
pub(crate) mod prompts;
use super::*;
use tauri::ipc::Channel;

const ROUTE: &str = "/engines/codex";
const NO_WRITE: &str = "当前设备或 Codex 不允许发送";
pub(crate) const UNKNOWN: &str = "暂时无法从原会话确认结果";
const DEADLINE: Duration = Duration::from_secs(20);

impl Operation {
    fn matches(&self, turn: &Value) -> bool {
        if let Some(id) = &self.turn_id {
            return turn["id"] == *id;
        }
        turn["items"].as_array().is_some_and(|items| {
            items
                .iter()
                .any(|item| item["type"] == "userMessage" && item["clientId"] == self.client_id)
        })
    }
    fn identify(&mut self, page: &Value) -> Result<Value> {
        let turn = page["data"]
            .as_array()
            .and_then(|a| a.iter().find(|t| self.matches(t)))
            .ok_or(UNKNOWN)?;
        let id = turn["id"]
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or(UNKNOWN)?;
        self.turn_id = Some(id.to_owned());
        Ok(turn.clone())
    }
}

pub(crate) struct Link {
    pub(crate) refs: Vec<resources::Resource>,
    files: Vec<media::Media>,
    ws: Socket,
    permission: Option<permissions::Mode>,
    effective: Value,
    page: Value,
    early: std::collections::VecDeque<Value>,
}

fn ready(thread: &Value) -> bool {
    thread["canAcceptDirectInput"] == true && thread["status"]["type"] == "idle"
}

impl Client {
    async fn codex_engine(&self) -> Result<Value> {
        if self.device["role"] != "operator" {
            return Err(NO_WRITE);
        }
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        let engine = catalog["engines"]
            .as_array()
            .and_then(|entries| {
                entries.iter().find(|e| {
                    e["id"] == "codex"
                        && e["status"] == "online"
                        && e["protocol"] == "agent-v1"
                        && e["capabilities"]
                            .as_array()
                            .is_some_and(|caps| caps.iter().any(|c| c == "runtime.full"))
                })
            })
            .ok_or(NO_WRITE)?;
        Ok(engine.clone())
    }

    pub(crate) async fn attach(&self, op: &Operation, writing: bool) -> Result<Link> {
        self.attach_media(op, writing, vec![]).await
    }
    pub(crate) async fn attach_media(
        &self,
        op: &Operation,
        writing: bool,
        files: Vec<media::Media>,
    ) -> Result<Link> {
        let engine = self.codex_engine().await?;
        let mut catalog = vec![];
        if writing && (op.selection.is_some() || !files.is_empty()) {
            if !models::available(Engine::Codex, &engine) {
                return Err("Codex 暂不支持选择模型或发送附件，请刷新");
            }
            catalog = self.fetch_models(Engine::Codex).await?;
            if let Some(s) = &op.selection {
                s.validate(Engine::Codex, &catalog)?;
            }
        }
        timeout(DEADLINE, async {
            let mut ws = self.open_with_capabilities(ROUTE, true).await?;
            let mut early = Default::default();
            let mut result = rpc_with_events(
                &mut ws,
                2,
                "thread/resume",
                json!({
                    "threadId":op.thread,"excludeTurns":true,
                    "initialTurnsPage":{"limit":20,"sortDirection":"desc","itemsView":"summary"}
                }),
                |msg| buffer(&mut early, op, msg),
            )
            .await?;
            let thread = &result["thread"];
            if thread["id"] != op.thread {
                return Err("恢复的会话与发送目标不符");
            }
            if writing && !ready(thread) {
                return Err("会话正在运行或不接受输入，请稍后刷新");
            }
            if !files.is_empty() {
                models::validate_media(&catalog, op.selection.as_ref(), &result["model"], &files)?;
            }
            Ok(Link {
                refs: vec![],
                files,
                ws,
                permission: None,
                effective: permissions::effective(&result),
                page: result["initialTurnsPage"].take(),
                early,
            })
        })
        .await
        .map_err(|_| TIMEOUT)?
    }
}

fn terminal(status: &Value) -> bool {
    matches!(
        status.as_str(),
        Some("completed" | "interrupted" | "failed")
    )
}

fn event(op: &Operation, msg: &Value) -> Option<Value> {
    let p = &msg["params"];
    let turn = op.turn_id.as_deref()?;
    if p["threadId"] != op.thread {
        return None;
    }
    let method = msg["method"].as_str()?;
    if method == "turn/completed" && p["turn"]["id"] == turn {
        return Some(json!({"type":"ended"}));
    }
    if p["turnId"] != turn {
        return None;
    }
    match method {
        "item/agentMessage/delta" => {
            Some(json!({"type":"delta","id":p["itemId"].as_str()?,"text":p["delta"].as_str()?}))
        }
        "item/completed" if p["item"]["type"] == "agentMessage" => Some(
            json!({"type":"replace","id":p["item"]["id"].as_str()?,"text":p["item"]["text"].as_str()?}),
        ),
        _ => runtime::live(method, p),
    }
}

// A server request, its matching patch or its resolution can precede
// the acknowledgement for turn/start or thread/resume.
fn buffer(queue: &mut std::collections::VecDeque<Value>, op: &Operation, msg: Value) {
    if msg["params"]["threadId"] != op.thread || queue.len() >= 128 {
        return;
    }
    if !msg["id"].is_null()
        || matches!(
            msg["method"].as_str(),
            Some(
                "thread/settings/updated"
                    | "serverRequest/resolved"
                    | "turn/plan/updated"
                    | "item/commandExecution/terminalInteraction"
                    | "item/started"
                    | "item/agentMessage/delta"
                    | "item/completed"
                    | "turn/completed"
            )
        )
    {
        queue.push_back(msg)
    }
}

impl Link {
    pub async fn start(&mut self, op: &mut Operation) -> Result<()> {
        let mut input = Vec::new();
        if !op.text.is_empty() {
            input.push(json!({"type":"text","text":op.text}));
        }
        for file in std::mem::take(&mut self.files) {
            input.push(serde_json::to_value(file).map_err(|_| REJECTED)?);
        }
        input.extend(self.refs.iter().map(resources::Resource::wire));
        let mut params = op.with_model(json!({
            "threadId":op.thread,"clientUserMessageId":op.client_id,
            "input":input
        }));
        if let Some(mode) = self.permission.take() {
            mode.apply(&mut params, false);
            if self.effective["mode"] != json!(mode) {
                self.effective = Value::Null;
            }
        }
        let ack = timeout(
            DEADLINE,
            rpc_with_events(&mut self.ws, 3, "turn/start", params, |msg| {
                buffer(&mut self.early, op, msg)
            }),
        )
        .await
        .map_err(|_| TIMEOUT)??;
        op.turn_id = Some(
            ack["turn"]["id"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or(UNKNOWN)?
                .to_owned(),
        );
        Ok(())
    }
    async fn snapshot(&mut self, op: &Operation) -> Result<Value> {
        timeout(
            DEADLINE,
            rpc(
                &mut self.ws,
                4,
                "thread/turns/list",
                json!({
                    "threadId":op.thread,"limit":20,"sortDirection":"desc","itemsView":"summary"
                }),
            ),
        )
        .await
        .map_err(|_| TIMEOUT)?
    }

    pub async fn follow(
        &mut self,
        op: &mut Operation,
        channel: &Channel<Value>,
        recover: bool,
        inbox: &prompts::Inbox,
    ) -> Result<Value> {
        if recover {
            if !self.page["data"].is_array() {
                self.page = self.snapshot(op).await?
            }
            let turn = op.identify(&self.page)?;
            if terminal(&turn["status"]) {
                self.page["effectivePermission"] = self.effective.clone();
                return Ok(self.page.take());
            }
            let items: Vec<_> = turn["items"]
                .as_array()
                .into_iter()
                .flatten()
                .filter(|i| i["type"] == "agentMessage")
                .map(|i| json!({"id":i["id"],"text":i["text"]}))
                .collect();
            let _ = channel.send(json!({"type":"snapshot","turn":op.turn_id,"items":items,"effective":self.effective}));
        } else {
            let _ = channel
                .send(json!({"type":"accepted","turn":op.turn_id,"effective":self.effective}));
        }
        let mut replies = inbox.subscribe();
        let mut prompts = prompts::Prompts::default();
        let _ = channel.send(prompts.offer_steer(op));
        // Periodically reattach if the peer went silent, including a lost
        // completion event. Never assume that a closed socket ends a turn.
        let mut ping = tokio::time::interval_at(
            tokio::time::Instant::now() + Duration::from_secs(25),
            Duration::from_secs(25),
        );
        let idle = tokio::time::sleep(Duration::from_secs(60));
        tokio::pin!(idle);
        let mut probing = false;
        let probe = tokio::time::sleep(Duration::ZERO);
        tokio::pin!(probe);
        loop {
            let msg = if let Some(msg) = self.early.pop_front() {
                msg
            } else {
                tokio::select! {
                    biased;
                    _=&mut idle=>return Err(TIMEOUT),
                    _=prompts.control_timeout()=>return Err(TIMEOUT),
                    _=&mut probe, if probing => return Err(TIMEOUT),
                    _=inbox.wake.notified(), if !probing => {
                        // Check for a half-open mobile socket without disrupting
                        // pending approvals on a healthy connection.
                        probing = true;
                        probe.as_mut().reset(tokio::time::Instant::now()+Duration::from_secs(6));
                        ping.reset_immediately();
                        continue;
                    }
                    _=ping.tick()=>{
                        timeout(Duration::from_secs(5),self.ws.send(Message::Ping(vec![]))).await.map_err(|_|TIMEOUT)?.map_err(|_|INTERRUPTED)?;
                        continue;
                    }
                    msg=next_json(&mut self.ws)=>msg?,
                    Some(reply)=replies.recv()=>{
                        prompts.respond(&mut self.ws,op,reply).await?;
                        idle.as_mut().reset(tokio::time::Instant::now()+Duration::from_secs(60));
                        continue;
                    }
                }
            };
            probing = false;
            if msg["method"] == "thread/settings/updated" && msg["params"]["threadId"] == op.thread
            {
                self.effective = permissions::effective(&msg["params"]["threadSettings"]);
                let _ = channel.send(json!({"type":"permission","effective":self.effective}));
                continue;
            }
            if msg.is_null() && prompts.waiting() {
                idle.as_mut()
                    .reset(tokio::time::Instant::now() + Duration::from_secs(60));
            }
            if let Some(e) = prompts.observe(op, &msg).or_else(|| event(op, &msg)) {
                idle.as_mut()
                    .reset(tokio::time::Instant::now() + Duration::from_secs(60));
                if e["type"] == "ended" {
                    break;
                }
                #[cfg(target_os = "android")]
                if let Some(alerts) = inbox.alerts.get() {
                    let kind = match e["type"].as_str() {
                        Some("prompt") if e["card"]["kind"] == "input" => Some("input"),
                        Some("prompt") => Some("approval"),
                        Some("resolved") if !prompts.waiting() => Some("clear"),
                        _ => None,
                    };
                    if let Some(k) = kind {
                        alerts.post(op, k, &msg["id"]).await;
                    }
                }
                let _ = channel.send(e);
            }
        }
        let mut page = self.snapshot(op).await?;
        page["effectivePermission"] = self.effective.clone();
        let turn = op.identify(&page)?;
        if !terminal(&turn["status"]) {
            return Err(UNKNOWN);
        }
        Ok(page)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn no_text_matching_or_cross_talk() {
        let mut op = Operation::new(Engine::Codex, "a".into(), "repeat".into()).unwrap();
        let mut page = json!({"data":[{"id":"t","items":[{"type":"userMessage","content":[{"text":"repeat"}]}]}]});
        assert!(op.identify(&page).is_err());
        page["data"][0]["items"][0]["clientId"] = json!(op.client_id);
        op.identify(&page).unwrap();
        let mut msg = json!({"method":"item/agentMessage/delta","params":{"threadId":"a","turnId":"t","itemId":"i","delta":"x"}});
        assert_eq!(event(&op, &msg).unwrap()["text"], "x");
        msg["params"]["threadId"] = json!("b");
        assert!(event(&op, &msg).is_none());
        msg["params"]["threadId"] = json!("a");
        msg["params"]["turnId"] = json!("another");
        assert!(event(&op, &msg).is_none());
        page["data"][0]["id"] = json!("another");
        assert!(op.identify(&page).is_err());
    }
    #[test]
    fn only_the_current_turn_can_finish_its_stream() {
        let mut op = Operation::new(Engine::Codex, "a".into(), "question".into()).unwrap();
        op.turn_id = Some("t".into());
        let mut msg =
            json!({"method":"turn/completed","params":{"threadId":"a","turn":{"id":"other"}}});
        assert!(event(&op, &msg).is_none());
        msg["params"]["turn"]["id"] = json!("t");
        assert_eq!(event(&op, &msg).unwrap()["type"], "ended");
        let item = json!({"method":"item/completed","params":{"threadId":"a","turnId":"t","item":{"type":"agentMessage","id":"i","text":"full"}}});
        assert_eq!(
            event(&op, &item),
            Some(json!({"type":"replace","id":"i","text":"full"}))
        );
        assert!(!terminal(&json!("inProgress")));
        assert!(!terminal(&Value::Null));
        for state in ["completed", "failed", "interrupted"] {
            assert!(terminal(&json!(state)));
        }
    }
    #[test]
    fn fail_closed() {
        assert!(!ready(&json!({"status":{"type":"idle"}})));
        assert!(!ready(
            &json!({"canAcceptDirectInput":true,"status":{"type":"active"}})
        ));
        assert!(Operation::new(Engine::Codex, "a".into(), "   ".into()).is_err());
    }
}
