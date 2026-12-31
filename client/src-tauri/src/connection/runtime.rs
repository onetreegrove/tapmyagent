// Present only public summaries. Do not forward reasoning content, tool
// arguments, desktop hook tokens or arbitrary server objects to the view.
use super::*;
use project::clean;
const INVALID: &str = "执行详情不完整，请刷新核对";

fn text(value: &Value, n: usize) -> String {
    let mut it = value.as_str().unwrap_or_default().chars();
    let mut out: String = it.by_ref().take(n).collect();
    if it.next().is_some() {
        out.push('…');
    }
    out
}
fn item(v: &Value) -> Option<Value> {
    let kind = v["type"].as_str()?;
    let (title, detail) = match kind {
        "reasoning" => (
            "推理摘要",
            v["summary"]
                .as_array()?
                .iter()
                .take(8)
                .map(|v| text(v, 1024))
                .collect::<Vec<_>>()
                .join("\n"),
        ),
        "plan" => ("计划", text(&v["text"], 8192)),
        "commandExecution" => (
            "命令",
            format!(
                "{}\n{}\n{}{}",
                text(&v["command"], 4096),
                text(&v["cwd"], 1024),
                v["exitCode"]
                    .as_i64()
                    .map(|code| format!("退出码 {code}\n"))
                    .unwrap_or_default(),
                text(&v["aggregatedOutput"], 16384)
            ),
        ),
        "fileChange" => (
            "文件变更",
            format!("{} 个文件", v["changes"].as_array()?.len()),
        ),
        "mcpToolCall" | "dynamicToolCall" | "collabAgentToolCall" => (
            "工具",
            format!("{} {}", text(&v["server"], 128), text(&v["tool"], 256))
                .trim()
                .into(),
        ),
        "webSearch" => ("搜索", text(&v["query"], 1024)),
        "enteredReviewMode" | "exitedReviewMode" => ("审查", text(&v["review"], 4096)),
        "contextCompaction" => ("上下文", "已压缩".into()),
        _ => return None,
    };
    if detail.trim().is_empty() {
        return None;
    }
    Some(
        json!({"title":title,"detail":detail,"status":text(&v["status"],80),"id":text(&v["id"],128)}),
    )
}
pub(super) fn live(method: &str, p: &Value) -> Option<Value> {
    let mut row = match method {
        "item/started" | "item/completed" => item(&p["item"])?,
        "turn/plan/updated" => {
            let lines = p["plan"]
                .as_array()?
                .iter()
                .take(64)
                .map(|v| {
                    let mark = match v["status"].as_str() {
                        Some("completed") => "✓",
                        Some("inProgress") => "▶",
                        _ => "○",
                    };
                    format!("{mark} {}", text(&v["step"], 256))
                })
                .collect::<Vec<_>>()
                .join("\n");
            json!({"title":"计划进度","id":"plan","detail":lines})
        }
        "item/commandExecution/terminalInteraction" => {
            json!({"title":"终端输入","process":text(&p["processId"],128),"id":text(&p["itemId"],128),"detail":text(&p["stdin"],2048)})
        }
        _ => return None,
    };
    row["turn"] = p["turnId"].clone();
    Some(json!({"type":"activity","row":row}))
}
fn history(page: &Value) -> Result<Value> {
    let mut rows = vec![];
    let mut remaining = 384 * 1024usize;
    let mut partial = false;
    'turns: for turn in page["data"].as_array().ok_or(INVALID)? {
        let mut items = vec![];
        for v in turn["items"].as_array().ok_or(INVALID)? {
            if let Some(row) = item(v) {
                let Some(rest) = remaining.checked_sub(row.to_string().len()) else {
                    partial = true;
                    break;
                };
                if items.len() >= 200 {
                    partial = true;
                    break;
                }
                remaining = rest;
                items.push(row);
            }
        }
        rows.push(
            json!({"id":text(&turn["id"],128),"status":text(&turn["status"],80),"items":items}),
        );
        if partial {
            break 'turns;
        }
    }
    Ok(
        json!({"turns":rows,"partial":partial,"cursor":page["nextCursor"].as_str().filter(|s|s.len()<=4096&&!s.is_empty())}),
    )
}
fn agent(t: &Value, parent: bool) -> Option<Value> {
    let id = t["id"]
        .as_str()
        .filter(|id| !id.is_empty() && id.len() <= 128 && clean(id))?;
    Some(
        json!({"id":id,"parent":parent,"name":t["agentNickname"].as_str().or_else(||t["name"].as_str()).unwrap_or(id).chars().take(160).collect::<String>(),
        "cwd":t["cwd"].as_str(),"status":{"type":text(&t["status"]["type"],64)},"archived":t["archived"]==true,"canAcceptDirectInput":t["canAcceptDirectInput"]}),
    )
}
fn terminals(page: &Value) -> Result<Value> {
    let rows:Vec<_>=page["data"].as_array().ok_or(INVALID)?.iter().take(100).map(|v|{
        json!({"process":text(&v["processId"],128),"id":text(&v["itemId"],128),"command":text(&v["command"],4096),"cwd":text(&v["cwd"],1024),
            "cpu":v["cpuPercent"].as_f64(),"rss":v["rssKb"].as_u64(),"pid":v["osPid"].as_u64()})
    }).collect();
    Ok(json!({"rows":rows,"partial":!page["nextCursor"].is_null()}))
}

impl Client {
    pub(super) async fn runtime(
        &self,
        engine: Engine,
        id: &str,
        cursor: Option<String>,
    ) -> Result<Value> {
        if engine == Engine::Agy {
            let snap=self.call("/engines/agy","thread/resume",json!({"threadId":id,"initialTurnsPage":{"limit":1,"sortDirection":"desc","itemsView":"summary"}})).await?;
            if snap["thread"]["id"] != id {
                return Err(INVALID);
            }
            let data = self
                .call(
                    "/engines/agy",
                    "desktop/inspect",
                    json!({"threadId":id,"section":"steps"}),
                )
                .await?;
            let rows: Vec<_> = data["data"]
                .as_array()
                .ok_or(INVALID)?
                .iter()
                .take(200)
                .map(|v| json!({"title":text(&v["title"],256),"detail":text(&v["detail"],1024)}))
                .collect();
            return Ok(
                json!({"turns":[{"id":"桌面步骤","status":snap["thread"]["status"]["type"],"items":rows}],
                "phase":text(&snap["desktopLive"]["phase"],80),"partial":data["data"].as_array().is_some_and(|a|a.len()>200)||snap["historyPartial"]==true}),
            );
        }
        let mut params = json!({"threadId":id,"sortDirection":"desc","limit":5,"itemsView":"full"});
        if let Some(c) = cursor {
            if c.is_empty() || c.len() > 4096 {
                return Err(INVALID);
            }
            params["cursor"] = json!(c);
        }
        history(
            &self
                .call("/engines/codex", "thread/turns/list", params)
                .await?,
        )
    }

    pub(super) async fn agents(&self, engine: Engine, id: &str) -> Result<Value> {
        let route = if engine == Engine::Codex {
            "/engines/codex"
        } else {
            "/engines/agy"
        };
        let read = |tid: &str| {
            self.call(
                route,
                "thread/read",
                json!({"threadId":tid,"includeTurns":false}),
            )
        };
        let response = read(id).await?;
        let t = &response["thread"];
        if t["id"] != id {
            return Err(INVALID);
        }
        let mut rows = vec![];
        if let Some(pid) = t["parentThreadId"]
            .as_str()
            .filter(|v| !v.is_empty() && *v != id)
        {
            let p = read(pid).await?;
            if p["thread"]["id"] != pid {
                return Err(INVALID);
            }
            rows.push(agent(&p["thread"], true).ok_or(INVALID)?);
        }
        let params = if engine == Engine::Codex {
            json!({"parentThreadId":id,"limit":100,"archived":false,"sourceKinds":["subAgent","subAgentReview","subAgentCompact","subAgentThreadSpawn","subAgentOther"]})
        } else {
            json!({"ancestorThreadId":id,"limit":100,"archived":false})
        };
        let children = self.call(route, "thread/list", params).await?;
        for c in children["data"].as_array().ok_or(INVALID)?.iter().take(100) {
            if c["id"] != id && c["parentThreadId"] == id {
                rows.push(agent(c, false).ok_or(INVALID)?);
            }
        }
        Ok(json!({"rows":rows,"partial":!children["nextCursor"].is_null()}))
    }
    pub(super) async fn terminals(&self, id: &str) -> Result<Value> {
        terminals(
            &self
                .call(
                    "/engines/codex",
                    "thread/backgroundTerminals/list",
                    json!({"threadId":id,"limit":100}),
                )
                .await?,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn expose_only_public_summaries_and_command_results() {
        let v=history(&json!({"data":[{"id":"t","items":[{"type":"reasoning","summary":["public"],"content":["private"]},{"type":"mcpToolCall","tool":"lookup","arguments":"private"},{"type":"commandExecution","command":"echo","exitCode":0,"aggregatedOutput":"QA"}]}]})).unwrap();
        let s = v.to_string();
        assert!(
            s.contains("public")
                && s.contains("lookup")
                && s.contains("退出码 0")
                && !s.contains("private")
        );
        let terminal = live(
            "item/commandExecution/terminalInteraction",
            &json!({"turnId":"a","itemId":"b","processId":"c","stdin":"x"}),
        )
        .unwrap();
        assert_eq!(terminal["row"]["turn"], "a");
        assert_eq!(terminal["row"]["process"], "c");
        assert!(live("item/reasoning/textDelta", &json!({})).is_none());
    }
}
