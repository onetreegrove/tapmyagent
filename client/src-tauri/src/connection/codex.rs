// One interactive turn at a time. Only start() can write to Codex.
// Reconciliation uses server identities, never message text or timestamps.
use super::*;
use serde::{Deserialize, Serialize};
use tauri::ipc::Channel;

const ROUTE: &str = "/engines/codex";
const NO_WRITE: &str = "当前设备或 Codex 不允许发送";
pub(crate) const UNKNOWN: &str = "暂时无法从原会话确认结果";
const DEADLINE: Duration = Duration::from_secs(20);

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Operation {
    pub thread: String,
    pub text: String,
    pub client_id: String,
    pub turn_id: Option<String>,
}

impl Operation {
    pub fn new(thread: String, text: String) -> Result<Self> {
        if text.trim().is_empty()
            || text.len() > 64 * 1024
            || thread.is_empty()
            || thread.len() > 128
        {
            return Err("请填写有效的会话和文本，最多 64 KiB");
        }
        Ok(Self {
            thread,
            text,
            client_id: uuid::Uuid::new_v4().to_string(),
            turn_id: None,
        })
    }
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
    ws: Socket,
    page: Value,
    early: std::collections::VecDeque<Value>,
}

fn ready(thread: &Value) -> bool {
    thread["canAcceptDirectInput"] == true && thread["status"]["type"] == "idle"
}

impl Client {
    pub(crate) async fn attach(&self, op: &Operation, writing: bool) -> Result<Link> {
        if self.device["role"] != "operator" {
            return Err(NO_WRITE);
        }
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        let enabled = catalog["engines"].as_array().is_some_and(|entries| {
            entries.iter().any(|e| {
                e["id"] == "codex"
                    && e["status"] == "online"
                    && e["protocol"] == "agent-v1"
                    && e["capabilities"]
                        .as_array()
                        .is_some_and(|caps| caps.iter().any(|c| c == "runtime.full"))
            })
        });
        if !enabled {
            return Err(NO_WRITE);
        }
        timeout(DEADLINE, async {
            let mut ws = self.open(ROUTE).await?;
            let mut result = rpc(
                &mut ws,
                2,
                "thread/resume",
                json!({
                    "threadId":op.thread,"excludeTurns":true,
                    "initialTurnsPage":{"limit":20,"sortDirection":"desc","itemsView":"summary"}
                }),
            )
            .await?;
            let thread = &result["thread"];
            if thread["id"] != op.thread {
                return Err("恢复的会话与发送目标不符");
            }
            if writing && !ready(thread) {
                return Err("会话正在运行或不接受输入，请稍后刷新");
            }
            Ok(Link {
                ws,
                page: result["initialTurnsPage"].take(),
                early: Default::default(),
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
        "item/commandExecution/requestApproval"
        | "item/fileChange/requestApproval"
        | "item/tool/requestUserInput" => Some(json!({"type":"waiting"})),
        _ => None,
    }
}

impl Link {
    pub async fn start(&mut self, op: &mut Operation) -> Result<()> {
        let ack = timeout(
            DEADLINE,
            rpc_with_events(
                &mut self.ws,
                3,
                "turn/start",
                json!({
                    "threadId":op.thread,"clientUserMessageId":op.client_id,
                    "input":[{"type":"text","text":op.text}]
                }),
                |msg| {
                    // Some runtimes send events before acknowledging turn/start.
                    if msg["params"]["threadId"] == op.thread
                        && self.early.len() < 64
                        && matches!(
                            msg["method"].as_str(),
                            Some("item/agentMessage/delta" | "item/completed" | "turn/completed")
                        )
                    {
                        self.early.push_back(msg);
                    }
                },
            ),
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
    ) -> Result<Value> {
        if recover {
            if !self.page["data"].is_array() {
                self.page = self.snapshot(op).await?
            }
            let turn = op.identify(&self.page)?;
            if terminal(&turn["status"]) {
                return Ok(self.page.take());
            }
            let items: Vec<_> = turn["items"]
                .as_array()
                .into_iter()
                .flatten()
                .filter(|i| i["type"] == "agentMessage")
                .map(|i| json!({"id":i["id"],"text":i["text"]}))
                .collect();
            let _ = channel.send(json!({"type":"snapshot","turn":op.turn_id,"items":items}));
        } else {
            let _ = channel.send(json!({"type":"accepted","turn":op.turn_id}));
        }
        // Periodically reattach if the peer went silent, including a lost
        // completion event. Never assume that a closed socket ends a turn.
        let mut ping = tokio::time::interval_at(
            tokio::time::Instant::now() + Duration::from_secs(25),
            Duration::from_secs(25),
        );
        let idle = tokio::time::sleep(Duration::from_secs(60));
        tokio::pin!(idle);
        loop {
            let msg = if let Some(msg) = self.early.pop_front() {
                msg
            } else {
                tokio::select! {
                    _=&mut idle=>return Err(TIMEOUT),
                    _=ping.tick()=>{
                        timeout(Duration::from_secs(5),self.ws.send(Message::Ping(vec![]))).await.map_err(|_|TIMEOUT)?.map_err(|_|INTERRUPTED)?;
                        continue;
                    }
                    msg=next_json(&mut self.ws)=>msg?,
                }
            };
            if let Some(e) = event(op, &msg) {
                idle.as_mut()
                    .reset(tokio::time::Instant::now() + Duration::from_secs(60));
                if e["type"] == "ended" {
                    break;
                }
                let _ = channel.send(e);
            }
        }
        let page = self.snapshot(op).await?;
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
        let mut op = Operation::new("a".into(), "repeat".into()).unwrap();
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
        let mut op = Operation::new("a".into(), "question".into()).unwrap();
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
        assert!(Operation::new("a".into(), "   ".into()).is_err());
    }
}
