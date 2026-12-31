use super::*;
use crate::connection::project::clean;
use std::collections::HashSet;

pub(crate) const FORK_UNKNOWN: &str =
    "未确认分支或分支范围。请关闭窗口并刷新会话列表核对，不会自动重复创建。";
const STALE: &str = "原会话或所选轮次已变化，请刷新后重新选择";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Fork {
    pub latest: bool,
    // Required even in latest mode so a stale selection cannot silently
    // include new messages written on another device.
    through: String,
}

fn valid(id: &str) -> bool {
    !id.trim().is_empty() && id.len() <= 128 && id != "pending" && clean(id)
}

fn terminal(turn: &Value) -> bool {
    matches!(
        turn["status"].as_str(),
        Some("completed" | "failed" | "interrupted")
    )
}

impl Fork {
    fn params(&self, source: &str) -> Result<Value> {
        if !valid(source) || !valid(&self.through) {
            return Err(STALE);
        }
        let mut params =
            json!({"threadId":source,"excludeTurns":true,"deferGoalContinuation":true});
        if !self.latest {
            params["lastTurnId"] = json!(self.through);
        }
        Ok(params)
    }

    async fn check_turn(&self, ws: &mut Socket, source: &str) -> Result<u32> {
        let mut params = json!({"threadId":source,"sortDirection":"desc","itemsView":"notLoaded",
            "limit":if self.latest {1} else {100}});
        let mut seen = HashSet::new();
        for seq in 2.. {
            let page = rpc(ws, seq, "thread/turns/list", params.clone()).await?;
            let rows = page["data"].as_array().ok_or(STALE)?;
            let target = if self.latest {
                rows.first()
            } else {
                rows.iter().find(|r| r["id"] == self.through)
            };
            if let Some(turn) = target {
                return (turn["id"] == self.through && terminal(turn))
                    .then_some(seq + 1)
                    .ok_or(STALE);
            }
            let cursor = page["nextCursor"]
                .as_str()
                .filter(|c| !c.is_empty())
                .ok_or(STALE)?;
            if self.latest || !seen.insert(cursor.to_owned()) {
                return Err(STALE);
            }
            params["cursor"] = json!(cursor);
        }
        Err(STALE)
    }
}

impl Client {
    // thread/list can omit forkedFromId even for a newly created branch.
    // Return just the parent id from a metadata-only read.
    pub(crate) async fn fork_source(&self, thread: &str) -> Result<Option<String>> {
        if self.device["role"] != "operator" || !valid(thread) {
            return Err(DENIED);
        }
        let reply = self
            .call(
                ROUTE,
                "thread/read",
                json!({"threadId":thread,"includeTurns":false}),
            )
            .await?;
        let row = &reply["thread"];
        if row["id"] != thread {
            return Err(STALE);
        }
        Ok(row["forkedFromId"]
            .as_str()
            .filter(|id| valid(id) && *id != thread)
            .map(str::to_owned))
    }

    pub(crate) async fn fork_thread(&self, source: &str, request: Fork) -> Result<Value> {
        let params = request.params(source)?;
        if !create::has(&self.codex_engine().await?, "thread.create") {
            return Err("当前网关不支持创建分支");
        }
        let parent = self.lookup_thread(source, false).await?;
        if request.latest
            && (!matches!(
                parent["status"]["type"].as_str(),
                Some("idle" | "notLoaded")
            ) || self
                .pending
                .as_ref()
                .is_some_and(|op| op.engine == Engine::Codex && op.thread == source))
        {
            return Err("请先等待当前轮次结束并核对发送结果，或选择已结束的历史轮次");
        }
        let (mut ws, seq) = timeout(DEADLINE, async {
            let mut ws = self.open_with_capabilities(ROUTE, true).await?;
            let seq = request.check_turn(&mut ws, source).await?;
            Result::Ok((ws, seq))
        })
        .await
        .map_err(|_| TIMEOUT)??;

        // Never retry thread/fork. An unacknowledged call may have created
        // a persistent thread. Do not guess its identity from a title.
        let reply = match timeout(DEADLINE, rpc(&mut ws, seq, "thread/fork", params)).await {
            Ok(Ok(value)) => value,
            Ok(Err(REJECTED)) => return Err("Codex 拒绝创建分支，请刷新并检查所选轮次"),
            _ => return Err(FORK_UNKNOWN),
        };
        let thread = &reply["thread"];
        let id = thread["id"]
            .as_str()
            .filter(|id| valid(id) && *id != source)
            .ok_or(FORK_UNKNOWN)?;
        if thread["forkedFromId"] != source
            || thread["cwd"] != parent["cwd"]
            || thread["ephemeral"] == true
        {
            return Err(FORK_UNKNOWN);
        }
        let page = timeout(
            DEADLINE,
            rpc(
                &mut ws,
                seq + 1,
                "thread/turns/list",
                json!({"threadId":id,"sortDirection":"desc","itemsView":"summary","limit":20}),
            ),
        )
        .await
        .ok()
        .and_then(Result::ok)
        .ok_or(FORK_UNKNOWN)?;
        if page["data"][0]["id"] != request.through || !terminal(&page["data"][0]) {
            return Err(FORK_UNKNOWN);
        }
        Ok(
            json!({"thread":{"id":id, "forkedFromId":source, "cwd":thread["cwd"],
            "projectId":thread["projectId"], "name":thread["name"], "preview":thread["preview"],
            "status":thread["status"], "canAcceptDirectInput":thread["canAcceptDirectInput"],
            "updatedAt":thread["updatedAt"]}, "page":page}),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn request(latest: bool, through: &str) -> Fork {
        Fork {
            latest,
            through: through.into(),
        }
    }

    #[test]
    fn fork_uses_id_only_and_an_inclusive_boundary() {
        let mut full = request(true, "end").params("src").unwrap();
        assert_eq!(
            full,
            json!({"threadId":"src","excludeTurns":true,"deferGoalContinuation":true})
        );
        full["lastTurnId"] = json!("end");
        assert_eq!(request(false, "end").params("src").unwrap(), full);
        for invalid in ["", "pending", " ", "a\nb", &"x".repeat(129)] {
            assert!(request(false, invalid).params("src").is_err());
            assert!(request(true, "end").params(invalid).is_err());
        }
        assert!(serde_json::from_value::<Fork>(
            json!({"latest":true,"through":"ok","path":"/other"})
        )
        .is_err());
        assert!(!terminal(&json!({"status":"inProgress"})));
        assert!(!terminal(&json!({})));
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_fork() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut c = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        assert!(c
            .fork_thread("source", request(false, "early"))
            .await
            .is_err());
        c.device["role"] = json!("operator");
        c.pending = Some(Operation::new(Engine::Codex, "source".into(), "pending".into()).unwrap());
        assert!(c
            .fork_thread("source", request(true, "last"))
            .await
            .is_err());
        c.pending = None;
        for invalid in [
            request(true, "early"),
            request(false, "busy"),
            request(false, "missing"),
        ] {
            assert_eq!(c.fork_thread("source", invalid).await, Err(STALE));
        }
        let full = c
            .fork_thread("source", request(true, "last"))
            .await
            .unwrap();
        assert_eq!(full["thread"]["id"], "branch-all");
        assert_eq!(full["page"]["data"].as_array().unwrap().len(), 2);
        let part = c
            .fork_thread("source", request(false, "early"))
            .await
            .unwrap();
        assert_eq!(part["thread"]["forkedFromId"], "source");
        assert_eq!(
            c.fork_source("branch-early").await.unwrap().as_deref(),
            Some("source")
        );
        assert_eq!(part["page"]["data"].as_array().unwrap().len(), 1);
        for id in ["bad-range", "lost"] {
            assert_eq!(
                c.fork_thread("source", request(false, id)).await,
                Err(FORK_UNKNOWN)
            );
        }
    }
}
