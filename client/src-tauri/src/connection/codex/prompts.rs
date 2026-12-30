// One inbox per live Codex socket. The webview only sees opaque, single-use
// keys. The server's JSON-RPC ids and grant contents never come from the UI.
use super::*;
use std::{
    collections::{HashMap, HashSet},
    sync::Mutex,
};
use tokio::sync::{mpsc, oneshot};

const STALE: &str = "请求已失效，请核对当前会话";
const INVALID: &str = "请检查所选操作或补充答案";
const UNCONFIRMED: &str = "连接中断，答复结果待核对";
const COMMAND: &str = "item/commandExecution/requestApproval";
const FILE: &str = "item/fileChange/requestApproval";
const PERMISSIONS: &str = "item/permissions/requestApproval";
const INPUT: &str = "item/tool/requestUserInput";

#[derive(Default)]
pub(crate) struct Inbox(Mutex<Option<mpsc::Sender<Reply>>>);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Answer {
    key: String,
    thread: String,
    turn: String,
    decision: String,
    #[serde(default)]
    answers: Vec<String>,
}

pub(super) struct Reply {
    answer: Answer,
    done: oneshot::Sender<Result<()>>,
}

impl Inbox {
    pub(super) fn subscribe(&self) -> mpsc::Receiver<Reply> {
        let (tx, rx) = mpsc::channel(4);
        *self.0.lock().unwrap() = Some(tx);
        rx
    }
}

#[tauri::command]
pub(crate) async fn answer_codex(
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: String,
    answer: Answer,
) -> Result<()> {
    let (done, rx) = oneshot::channel();
    let track = writer
        .find(&profile, Engine::Codex, &answer.thread)
        .ok_or(STALE)?;
    track
        .codex
        .0
        .lock()
        .unwrap()
        .as_ref()
        .ok_or(STALE)?
        .try_send(Reply { answer, done })
        .map_err(|_| STALE)?;
    rx.await.unwrap_or(Err(UNCONFIRMED))
}

struct Request {
    id: Value,
    item: String,
    card: Value,
}

fn choices(p: &Value, allow: bool) -> Vec<&'static str> {
    ["decline", "cancel", "accept"]
        .into_iter()
        .filter(|v| {
            (*v != "accept" || allow)
                && (p["availableDecisions"].is_null()
                    || p["availableDecisions"]
                        .as_array()
                        .is_some_and(|a| a.iter().any(|d| d == v)))
        })
        .collect()
}

fn card(method: &str, p: &Value, changes: Option<&Value>) -> Option<Value> {
    let mut data = match method {
        COMMAND => {
            let command = p["command"].as_str().filter(|s| !s.trim().is_empty());
            let supported = p["kind"].is_null()
                || matches!(
                    p["kind"].as_str(),
                    Some("command" | "humanCommand" | "writeStdin")
                );
            json!({"kind":"command","command":command,"action":p["kind"],
                "network":p["networkApprovalContext"],"permissions":p["additionalPermissions"],
                "choices":choices(p,supported && (command.is_some() || p["networkApprovalContext"].is_object()))})
        }
        FILE => {
            // Never approve an unseen patch or a session-wide write grant.
            let visible = changes.and_then(Value::as_array).is_some_and(|a| {
                !a.is_empty()
                    && a.iter().all(|c| {
                        c["path"]
                            .as_str()
                            .is_some_and(|path| !path.trim().is_empty())
                            && c["diff"].as_str().is_some_and(|diff| !diff.is_empty())
                            && matches!(
                                c["kind"]["type"].as_str(),
                                Some("add" | "delete" | "update")
                            )
                    })
            });
            json!({"kind":"file","changes":changes.filter(|_|visible),"root":p["grantRoot"],
                "choices":choices(p,visible && p["grantRoot"].is_null())})
        }
        PERMISSIONS => {
            let grants = p["permissions"].as_object()?;
            if grants.is_empty() || grants.keys().any(|k| k != "fileSystem" && k != "network") {
                return None;
            }
            json!({"kind":"permissions","permissions":grants,"choices":["decline","accept"]})
        }
        INPUT => {
            let questions = p["questions"].as_array()?;
            let mut ids = HashSet::new();
            if questions.is_empty() || questions.len() > 32 {
                return None;
            }
            for q in questions {
                let id = q["id"].as_str()?;
                if id.is_empty() || !ids.insert(id) || q["question"].as_str()?.trim().is_empty() {
                    return None;
                }
                if !q["options"].is_null() {
                    for option in q["options"].as_array()? {
                        if option["label"].as_str()?.trim().is_empty() {
                            return None;
                        }
                    }
                }
            }
            json!({"kind":"input","questions":questions,"choices":["answer"]})
        }
        _ => return None,
    };
    data["cwd"] = p["cwd"].clone();
    data["reason"] = p["reason"].clone();
    data["environment"] = p["environmentId"].clone();
    Some(data)
}

impl Request {
    fn result(&self, answer: &Answer) -> Result<Value> {
        let d = answer.decision.as_str();
        if !self.card["choices"]
            .as_array()
            .is_some_and(|a| a.iter().any(|v| v == d))
        {
            return Err(INVALID);
        }
        if self.card["kind"] == "input" {
            let questions = self.card["questions"].as_array().ok_or(INVALID)?;
            if questions.len() != answer.answers.len() {
                return Err(INVALID);
            }
            let mut answers = json!({});
            for (q, a) in questions.iter().zip(&answer.answers) {
                if a.trim().is_empty() || a.len() > 8192 || a.contains('\0') {
                    return Err(INVALID);
                }
                if q["isOther"] != true
                    && q["options"].as_array().is_some_and(|options| {
                        !options.is_empty() && !options.iter().any(|o| o["label"] == *a)
                    })
                {
                    return Err(INVALID);
                }
                answers[q["id"].as_str().ok_or(INVALID)?] = json!({"answers":[a]});
            }
            return Ok(json!({"answers":answers}));
        }
        if !answer.answers.is_empty() {
            return Err(INVALID);
        }
        if self.card["kind"] == "permissions" {
            let grants = if d == "accept" {
                self.card["permissions"].clone()
            } else {
                json!({})
            };
            return Ok(json!({"permissions":grants,"scope":"turn"}));
        }
        Ok(json!({"decision":d}))
    }
}

#[derive(Default)]
pub(super) struct Prompts {
    pending: HashMap<String, Request>,
    seen: HashSet<Value>,
    changes: HashMap<String, Value>,
    steer_key: Option<String>,
    steering: Option<(String, oneshot::Sender<Result<()>>)>,
}
impl Prompts {
    pub(super) fn offer_steer(&mut self, op: &Operation) -> Value {
        self.steer_key = Some(uuid::Uuid::new_v4().to_string());
        json!({"type":"steer","turn":op.turn_id,"key":self.steer_key})
    }

    pub(super) fn waiting(&self) -> bool {
        !self.pending.is_empty()
    }

    pub(super) fn observe(&mut self, op: &Operation, msg: &Value) -> Option<Value> {
        if let Some((id, _)) = &self.steering {
            if msg.get("method").is_none() && msg["id"] == *id {
                let (_, done) = self.steering.take()?;
                let result = if !msg["error"].is_null() {
                    Err("Codex 拒绝补充，请核对当前轮次")
                } else if msg["result"]["turnId"] == op.turn_id.as_deref()? {
                    Ok(())
                } else {
                    Err(UNCONFIRMED)
                };
                let _ = done.send(result);
                let mut event = self.offer_steer(op);
                if let Err(problem) = result {
                    event["problem"] = json!(problem)
                }
                return Some(event);
            }
        }
        let p = &msg["params"];
        let method = msg["method"].as_str()?;
        if p["threadId"] != op.thread {
            return None;
        }
        if method == "serverRequest/resolved" {
            let id = &p["requestId"];
            self.seen.insert(id.clone());
            return self.remove(|r| r.id == *id);
        }
        let turn = op.turn_id.as_deref()?;
        if p["turnId"] != turn {
            return None;
        }
        if matches!(method, "item/started" | "item/completed") {
            let i = &p["item"];
            let id = i["id"].as_str()?;
            if method == "item/completed" {
                self.changes.remove(id);
                return self.remove(|r| r.item == id && r.card["kind"] != "input");
            }
            if i["type"] == "fileChange" {
                self.changes.insert(id.to_owned(), i["changes"].clone());
            }
            return None;
        }
        if !matches!(method, COMMAND | FILE | INPUT | PERMISSIONS) {
            return None;
        }
        let fallback = || Some(json!({"type":"waiting"}));
        let id = &msg["id"];
        if !(id.is_i64() || id.as_str().is_some_and(|s| !s.is_empty())) {
            return fallback();
        }
        if !self.seen.insert(id.clone()) {
            return None;
        }
        let Some(item) = p["itemId"].as_str().filter(|s| !s.is_empty()) else {
            return fallback();
        };
        let Some(data) = card(method, p, self.changes.get(item)) else {
            return fallback();
        };
        let key = uuid::Uuid::new_v4().to_string();
        let event = json!({"type":"prompt","turn":turn,"key":key,"card":data});
        self.pending.insert(
            key,
            Request {
                id: id.clone(),
                item: item.into(),
                card: data,
            },
        );
        Some(event)
    }

    fn remove(&mut self, matches: impl Fn(&Request) -> bool) -> Option<Value> {
        let mut keys = vec![];
        self.pending.retain(|k, r| {
            if matches(r) {
                keys.push(k.clone());
                false
            } else {
                true
            }
        });
        (!keys.is_empty()).then(|| json!({"type":"resolved","keys":keys}))
    }

    fn take(&mut self, op: &Operation, answer: &Answer) -> Result<Value> {
        if op.thread != answer.thread || op.turn_id.as_ref() != Some(&answer.turn) {
            return Err(STALE);
        }
        if answer.decision == "steer" {
            if self.waiting() || self.steer_key.as_ref() != Some(&answer.key) {
                return Err(STALE);
            }
            let [text] = answer.answers.as_slice() else {
                return Err(INVALID);
            };
            if text.trim().is_empty() || text.len() > 8192 || text.contains('\0') {
                return Err(INVALID);
            }
            self.steer_key = None;
            return Ok(json!({"id":answer.key,"method":"turn/steer","params":{
                "threadId":op.thread,"expectedTurnId":op.turn_id,"clientUserMessageId":answer.key,
                "input":[{"type":"text","text":text}]
            }}));
        }
        let req = self.pending.get(&answer.key).ok_or(STALE)?;
        let result = req.result(answer)?;
        let response = json!({"id":req.id,"result":result});
        self.pending.remove(&answer.key);
        Ok(response)
    }

    pub(super) async fn respond(
        &mut self,
        ws: &mut Socket,
        op: &Operation,
        reply: Reply,
    ) -> Result<()> {
        let Reply { answer, done } = reply;
        let response = match self.take(op, &answer) {
            Ok(response) => response,
            Err(e) => {
                let _ = done.send(Err(e));
                return Ok(());
            }
        };
        let sent = matches!(
            timeout(
                Duration::from_secs(5),
                ws.send(Message::Text(response.to_string()))
            )
            .await,
            Ok(Ok(()))
        );
        if !sent {
            let _ = done.send(Err(UNCONFIRMED));
            return Err(INTERRUPTED);
        }
        if answer.decision == "steer" {
            // Keep reading events while waiting for the matching RPC result.
            self.steering = Some((answer.key, done));
        } else {
            let _ = done.send(Ok(()));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn operation() -> Operation {
        let mut op = Operation::new(Engine::Codex, "a".into(), "test".into()).unwrap();
        op.turn_id = Some("t".into());
        op
    }
    fn request(method: &str) -> Value {
        json!({"id":7,"method":method,"params":{"threadId":"a","turnId":"t","itemId":"i",
            "command":"echo test","availableDecisions":["accept","cancel","acceptForSession"]}})
    }
    fn answer(event: &Value, decision: &str) -> Answer {
        Answer {
            key: event["key"].as_str().unwrap().into(),
            thread: "a".into(),
            turn: "t".into(),
            decision: decision.into(),
            answers: vec![],
        }
    }
    #[test]
    fn server_choices_are_scoped_to_the_exact_prompt_and_socket() {
        let mut prompts = Prompts::default();
        let op = operation();
        let mut cmd = request(COMMAND);
        cmd["params"]["turnId"] = json!("old");
        assert!(prompts.observe(&op, &cmd).is_none());
        let cmd = request(COMMAND);
        let event = prompts.observe(&op, &cmd).unwrap();
        assert!(prompts.observe(&op, &cmd).is_none());
        assert_eq!(event["card"]["choices"], json!(["cancel", "accept"]));
        for invalid in ["acceptForSession", "decline", "answer", "steer"] {
            assert!(prompts.take(&op, &answer(&event, invalid)).is_err());
        }
        let mut a = answer(&event, "accept");
        a.thread = "other".into();
        assert!(prompts.take(&op, &a).is_err());
        a.thread = "a".into();
        a.turn = "wrong".into();
        assert!(prompts.take(&op, &a).is_err());
        a.turn = "t".into();
        let mut fresh = Prompts::default();
        fresh.observe(&op, &cmd).unwrap();
        assert!(fresh.take(&op, &a).is_err());
        assert_eq!(
            prompts.take(&op, &a).unwrap(),
            json!({"id":7,"result":{"decision":"accept"}})
        );
        assert!(prompts.take(&op, &a).is_err());
    }

    #[test]
    fn desktop_resolution_removes_only_matching_id() {
        let mut prompts = Prompts::default();
        let op = operation();
        let mut cmd = request(COMMAND);
        let first = prompts.observe(&op, &cmd).unwrap();
        cmd["id"] = json!("7");
        let second = prompts.observe(&op, &cmd).unwrap();
        let resolved =
            json!({"method":"serverRequest/resolved","params":{"threadId":"a","requestId":7}});
        assert!(prompts.observe(&op, &resolved).is_some());
        assert!(prompts.observe(&op, &request(COMMAND)).is_none());
        assert!(prompts.take(&op, &answer(&first, "accept")).is_err());
        assert_eq!(
            prompts.take(&op, &answer(&second, "cancel")).unwrap()["id"],
            "7"
        );
    }

    #[test]
    fn multi_question_answers_use_server_ids_and_validate_choices() {
        let mut prompts = Prompts::default();
        let op = operation();
        let mut q = request(INPUT);
        q["params"]["questions"] = json!([
            {"id":"color","question":"color?","options":[{"label":"Green"}]},
            {"id":"note","question":"note?","isOther":true,"options":[{"label":"x"}]},
            {"id":"text","question":"text?"}
        ]);
        let event = prompts.observe(&op, &q).unwrap();
        let mut input = answer(&event, "answer");
        for invalid in [
            vec!["Green"],
            vec!["Blue", "note", "yes"],
            vec!["Green", "note", " "],
        ] {
            input.answers = invalid.into_iter().map(Into::into).collect();
            assert!(prompts.take(&op, &input).is_err());
        }
        input.answers = vec!["Green".into(), "其他".into(), "OK".into()];
        assert_eq!(
            prompts.take(&op, &input).unwrap(),
            json!({"id":7,"result":{"answers":{
                "color":{"answers":["Green"]},"note":{"answers":["其他"]},"text":{"answers":["OK"]}
            }}})
        );
    }

    #[test]
    fn only_visible_diffs_and_requested_turn_permissions_are_grantable() {
        let op = operation();
        let mut p = Prompts::default();
        let mut file = request(FILE);
        let invisible = p.observe(&op, &file).unwrap();
        assert!(p.take(&op, &answer(&invisible, "accept")).is_err());
        p.observe(&op,&json!({"method":"item/started","params":{"threadId":"a","turnId":"t","item":{
            "id":"i","type":"fileChange","changes":[{"path":"/one","kind":{"type":"add"},"diff":"+a"}]}}}));
        file["id"] = json!(8);
        file["params"]["grantRoot"] = json!("/scope");
        let broad = p.observe(&op, &file).unwrap();
        assert!(p.take(&op, &answer(&broad, "accept")).is_err());
        file["id"] = json!(9);
        file["params"]["grantRoot"] = Value::Null;
        let shown = p.observe(&op, &file).unwrap();
        assert!(p.take(&op, &answer(&shown, "accept")).is_ok());
        let mut perms = request(PERMISSIONS);
        perms["id"] = json!(10);
        perms["params"]["permissions"] = json!({"network":{"enabled":true}});
        let event = p.observe(&op, &perms).unwrap();
        assert_eq!(
            p.take(&op, &answer(&event, "accept")).unwrap()["result"],
            json!({"permissions":{"network":{"enabled":true}},"scope":"turn"})
        );
    }

    #[test]
    fn steer_is_fenced_by_turn_and_never_answers_an_approval() {
        let mut p = Prompts::default();
        let op = operation();
        let mut input = answer(&p.offer_steer(&op), "steer");
        input.answers = vec!["Green".into()];
        let prompt = p.observe(&op, &request(COMMAND)).unwrap();
        assert!(p.take(&op, &input).is_err());
        p.take(&op, &answer(&prompt, "cancel")).unwrap();
        let req = p.take(&op, &input).unwrap();
        assert_eq!(req["method"], "turn/steer");
        assert_eq!(req["params"]["expectedTurnId"], "t");
        assert_eq!(req["params"]["input"][0]["text"], "Green");
        assert!(p.take(&op, &input).is_err());
    }
}
