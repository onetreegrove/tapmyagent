use super::*;
use crate::connection::project::clean;

const CHANGED: &str = "会话、目录或能力已变化，请刷新后重新确认";
const UNCERTAIN: &str = "操作结果未知，请在桌面或执行详情核对。不会自动重试";

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
pub(crate) enum Command {
    Goal,
    Set {
        objective: String,
        active: bool,
        previous: Value,
    },
    Clear {
        previous: Value,
    },
    Review {
        instructions: String,
    },
    Compact,
    Shell {
        command: String,
        confirmed: bool,
    },
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Request {
    cwd: String,
    latest: Option<String>,
    action: Command,
}

fn valid(text: &str) -> bool {
    text.len() <= 8192 && !text.trim().is_empty() && text.lines().all(clean)
}
impl Command {
    fn prepare(&self, id: &str) -> Result<(&'static str, &'static str, Value)> {
        let target = json!({"threadId":id});
        match self {
            Self::Goal => Ok(("thread.goal", "thread/goal/get", target)),
            Self::Clear { .. } => Ok(("thread.goal", "thread/goal/clear", target)),
            Self::Set {
                objective, active, ..
            } if valid(objective) => Ok((
                "thread.goal",
                "thread/goal/set",
                json!({"threadId":id,"objective":objective,"status":if *active{"active"}else{"paused"}}),
            )),
            Self::Compact => Ok(("thread.compact", "thread/compact/start", target)),
            Self::Review { instructions } if instructions.is_empty() || valid(instructions) => {
                let target = if instructions.is_empty() {
                    json!({"type":"uncommittedChanges"})
                } else {
                    json!({"type":"custom","instructions":instructions})
                };
                Ok((
                    "thread.review",
                    "review/start",
                    json!({"threadId":id,"target":target,"delivery":"inline"}),
                ))
            }
            Self::Shell {
                command,
                confirmed: true,
            } if valid(command) && clean(command) => Ok((
                "thread.shell",
                "thread/shellCommand",
                json!({"threadId":id,"command":command}),
            )),
            _ => Err("请检查命令内容、长度或执行确认。Shell 仅支持单行命令"),
        }
    }
}
fn goal(id: &str, v: &Value) -> Result<Value> {
    let g = v.get("goal").ok_or(CHANGED)?;
    if g.is_null() || (g["threadId"] == id && g["objective"].is_string()) {
        Ok(g.clone())
    } else {
        Err(CHANGED)
    }
}
impl Request {
    fn check(&self, id: &str, r: &Value) -> Result<()> {
        let t = &r["thread"];
        let turns = r["initialTurnsPage"]["data"].as_array().ok_or(CHANGED)?;
        if t["id"] != id
            || t["cwd"] != self.cwd
            || !ready(t)
            || turns.first().map(|row| row["id"].as_str()) != self.latest.as_deref().map(Some)
            || turns.first().is_some_and(|v| v["status"] == "inProgress")
        {
            return Err(CHANGED);
        }
        Ok(())
    }
}

impl Client {
    pub(crate) async fn command(&self, id: &str, req: Request) -> Result<Value> {
        if id.is_empty()
            || !clean(id)
            || id.len() > 128
            || !req.cwd.starts_with('/')
            || !clean(&req.cwd)
            || self
                .pending
                .as_ref()
                .is_some_and(|p| p.engine == Engine::Codex && p.thread == id)
        {
            return Err(CHANGED);
        }
        let (cap, method, args) = req.action.prepare(id)?;
        let engine = self.codex_engine().await?;
        if !engine["capabilities"]
            .as_array()
            .is_some_and(|caps| caps.iter().any(|v| v == cap))
            || self.lookup_thread(id, false).await?["cwd"] != req.cwd
        {
            return Err(CHANGED);
        }
        if matches!(req.action, Command::Goal) {
            return goal(id, &self.call(ROUTE, method, args).await?);
        }
        let mut ws=timeout(DEADLINE,async {
            let mut ws=self.open(ROUTE).await?;
            let r=rpc(&mut ws,2,"thread/resume",json!({"threadId":id,"excludeTurns":true,"initialTurnsPage":{"limit":1,"sortDirection":"desc","itemsView":"summary"}})).await?;
            req.check(id,&r)?;
            if let Command::Set{previous,..}|Command::Clear{previous}=&req.action {
                let current=rpc(&mut ws,3,"thread/goal/get",json!({"threadId":id})).await?;
                if goal(id,&current)?!=*previous{return Err("目标已变化，请重新打开核对");}
            }
            Ok(ws)
        }).await.map_err(|_|TIMEOUT)??;
        // An RPC acknowledgement does not imply command completion. Only show
        // output for a user shell item observed on this thread after submission.
        let mut events = std::collections::VecDeque::new();
        let reply = match timeout(
            DEADLINE,
            rpc_with_events(&mut ws, 4, method, args, |event| {
                if events.len() < 32 {
                    events.push_back(event);
                }
            }),
        )
        .await
        {
            Ok(Ok(v)) if v.is_object() => v,
            Ok(Err(REVOKED)) => return Err(REVOKED),
            Ok(Err(REJECTED)) => return Err("Codex 拒绝了请求，请检查会话状态和权限"),
            _ => return Err(UNCERTAIN),
        };
        match req.action {
            Command::Set { objective, .. } if goal(id, &reply)?["objective"] == objective => {
                Ok(reply)
            }
            Command::Clear { .. } if reply["cleared"] == true => Ok(reply),
            Command::Review { .. }
                if reply["reviewThreadId"] == id && reply["turn"]["id"].is_string() =>
            {
                Ok(json!({"turn":reply["turn"]["id"]}))
            }
            Command::Compact => Ok(json!({})),
            Command::Shell { command, .. } => {
                let result = timeout(Duration::from_secs(5), async {
                    loop {
                        let event = match events.pop_front() {
                            Some(v) => v,
                            None => next_json(&mut ws).await?,
                        };
                        if let Some(out) = shell_output(&event, id, &req.cwd, &command) {
                            return Ok::<_, &str>(out);
                        }
                    }
                })
                .await;
                match result {
                    Ok(Ok(v)) => Ok(v),
                    Ok(Err(REVOKED)) => Err(REVOKED),
                    _ => Ok(json!({"pending":true})),
                }
            }
            _ => Err(UNCERTAIN),
        }
    }
}
fn shell_output(event: &Value, id: &str, cwd: &str, command: &str) -> Option<Value> {
    let p = &event["params"];
    let item = &p["item"];
    if event["method"] != "item/completed"
        || p["threadId"] != id
        || item["type"] != "commandExecution"
        || item["source"] != "userShell"
        || item["cwd"] != cwd
        || !p["turnId"].is_string()
        || !(item["command"] == command
            || item["commandActions"]
                .as_array()
                .is_some_and(|a| a.len() == 1 && a[0]["command"] == command))
    {
        return None;
    }
    let text = item["aggregatedOutput"].as_str().unwrap_or("");
    Some(
        json!({"turn":p["turnId"],"status":item["status"],"exitCode":item["exitCode"],"output":text.chars().take(32768).collect::<String>(),"partial":text.chars().nth(32768).is_some()}),
    )
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn binds_scope_revision_and_full_access_consent() {
        for cmd in ["", "ls\necho", "a\u{202e}b"] {
            assert!(Command::Shell {
                command: cmd.into(),
                confirmed: true
            }
            .prepare("t")
            .is_err());
        }
        assert!(Command::Shell {
            command: "pwd".into(),
            confirmed: false
        }
        .prepare("t")
        .is_err());
        let mut req = Request {
            cwd: "/w".into(),
            latest: Some("a".into()),
            action: Command::Compact,
        };
        let reply = json!({"thread":{"id":"t","cwd":"/w","status":{"type":"idle"},"canAcceptDirectInput":true},"initialTurnsPage":{"data":[{"id":"a"}]}});
        assert!(req.check("t", &reply).is_ok());
        assert!(req.check("other", &reply).is_err());
        req.latest = None;
        assert!(req.check("t", &reply).is_err());
        assert!(goal("x", &json!({"goal":{"threadId":"y","objective":"bad"}})).is_err());
        let v = json!({"method":"item/completed","params":{"turnId":"b","threadId":"t","item":{"type":"commandExecution","source":"userShell","cwd":"/w","commandActions":[{"command":"pwd"}],"exitCode":0}}});
        assert!(shell_output(&v, "t", "/w", "pwd").is_some());
        assert!(shell_output(&v, "t", "/w", "ls").is_none());
        assert!(shell_output(&v, "t", "/other", "pwd").is_none());
    }
}
