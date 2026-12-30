// Project reads are operator-only. The WebView can choose a thread, never a search root.
use super::*;

const CODEX: &str = "/engines/codex";
const AGY: &str = "/engines/agy";
const UNAVAILABLE: &str = "该会话暂不支持此操作，请刷新";
const INVALID: &str = "项目响应不完整，请重试";

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase", deny_unknown_fields)]
pub(crate) enum Query {
    Paths { query: String },
    Changes { cursor: Option<String> },
}

fn clean(s: &str) -> bool {
    !s.chars()
        .any(|c| c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

fn paths(response: &Value, root: Option<&str>) -> Result<Value> {
    let rows = response[if root.is_some() { "files" } else { "data" }]
        .as_array()
        .ok_or(INVALID)?;
    let mut names = Vec::new();
    for row in rows {
        let (Some(path), dir) = (
            match root {
                Some(cwd) if row["root"] == cwd => row["path"].as_str(),
                Some(_) => continue,
                None => row["name"].as_str(),
            },
            row["match_type"] == "directory",
        ) else {
            continue;
        };
        let relative = path.strip_suffix('/').unwrap_or(path);
        if path.len() > 1024
            || !clean(path)
            || path.contains('\\')
            || relative
                .split('/')
                .any(|seg| seg.is_empty() || seg == "." || seg == "..")
        {
            continue;
        }
        let name = if dir {
            format!("{relative}/")
        } else {
            path.to_owned()
        };
        if !names.contains(&name) {
            names.push(name);
        }
        if names.len() == 24 {
            break;
        }
    }
    Ok(json!(names))
}

fn changes(engine: Engine, page: &Value) -> Result<Value> {
    let mut rows = Vec::new();
    let mut remaining = 256 * 1024usize;
    let mut partial = false;
    let mut push = |file: &Value, label: String| {
        let Some(path) = file["path"]
            .as_str()
            .filter(|s| !s.is_empty() && s.len() <= 4096)
        else {
            partial = true;
            return;
        };
        if rows.len() >= 100 {
            partial = true;
            return;
        }
        let diff = file["diff"].as_str().filter(|s| !s.is_empty()).filter(|s| {
            if s.len() > remaining || s.len() > 96 * 1024 {
                partial = true;
                return false;
            }
            remaining -= s.len();
            true
        });
        let dest = file["kind"]["move_path"]
            .as_str()
            .filter(|s| s.len() <= 4096);
        rows.push(json!({"path":path,"label":label,"diff":diff,"destination":dest}));
    };
    let data = page["data"].as_array().ok_or(INVALID)?;
    for row in data {
        if engine == Engine::Agy {
            let label = row["title"]
                .as_str()
                .filter(|v| v.len() < 512)
                .unwrap_or("文件变更");
            push(row, label.to_owned());
            continue;
        }
        for item in row["items"].as_array().ok_or(INVALID)? {
            if item["type"] != "fileChange" || item["status"] != "completed" {
                continue;
            }
            for file in item["changes"].as_array().ok_or(INVALID)? {
                let kind = match file["kind"]["type"].as_str() {
                    Some("add") => "新增",
                    Some("delete") => "删除",
                    Some("update") => "修改",
                    _ => "变更",
                };
                push(
                    file,
                    format!(
                        "{} · {}",
                        row["id"]
                            .as_str()
                            .unwrap_or("")
                            .chars()
                            .take(8)
                            .collect::<String>(),
                        kind
                    ),
                );
            }
        }
    }
    let cursor = page["nextCursor"]
        .as_str()
        .filter(|s| !s.is_empty() && s.len() <= 4096);
    Ok(json!({"rows":rows,"partial":partial,"cursor":cursor,"count":data.len()}))
}

impl Client {
    pub(crate) async fn project(
        &self,
        engine: Engine,
        thread: String,
        request: Query,
    ) -> Result<Value> {
        if self.device["role"] != "operator" || thread.is_empty() || thread.len() > 128 {
            return Err(UNAVAILABLE);
        }
        let cap = match (&request, engine) {
            (Query::Paths { .. }, Engine::Codex) => "input.files",
            (Query::Paths { .. }, Engine::Agy) => "input.paths",
            (Query::Changes { .. }, Engine::Codex) => "runtime.full",
            (Query::Changes { .. }, Engine::Agy) => "desktop.inspect",
        };
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        if !catalog["engines"].as_array().is_some_and(|rows| {
            rows.iter().any(|e| {
                e["id"] == json!(engine)
                    && (e["status"] == "online"
                        || (cap == "desktop.inspect" && e["status"] == "history"))
                    && e["protocol"] == "agent-v1"
                    && e["capabilities"]
                        .as_array()
                        .is_some_and(|caps| caps.iter().any(|c| c == cap))
            })
        }) {
            return Err(UNAVAILABLE);
        }
        match request {
            Query::Paths { query } => {
                if query.trim().is_empty() || query.encode_utf16().count() > 128 || !clean(&query) {
                    return Err("请输入 1 到 128 个字符");
                }
                if engine == Engine::Agy {
                    return paths(
                        &self
                            .call(AGY, "input/paths", json!({"threadId":thread,"query":query}))
                            .await?,
                        None,
                    );
                }
                let result = self
                    .call(
                        CODEX,
                        "thread/read",
                        json!({"threadId":thread,"includeTurns":false}),
                    )
                    .await?;
                let t = &result["thread"];
                let cwd = t["cwd"]
                    .as_str()
                    .filter(|s| t["id"] == thread && s.starts_with('/') && s.len() > 1 && clean(s))
                    .ok_or(UNAVAILABLE)?;
                paths(
                    &self
                        .call(
                            CODEX,
                            "fuzzyFileSearch",
                            json!({"roots":[cwd],"query":query}),
                        )
                        .await?,
                    Some(cwd),
                )
            }
            Query::Changes { cursor } => {
                let page = if engine == Engine::Codex {
                    let mut params = json!({"threadId":thread,"limit":5,"sortDirection":"desc","itemsView":"full"});
                    if let Some(c) = cursor.filter(|s| !s.is_empty() && s.len() <= 4096) {
                        params["cursor"] = json!(c);
                    }
                    self.call(CODEX, "thread/turns/list", params).await?
                } else {
                    self.call(
                        AGY,
                        "desktop/inspect",
                        json!({"threadId":thread,"section":"changes","includeEdits":true}),
                    )
                    .await?
                };
                changes(engine, &page)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_relative_matches_from_the_target_project() {
        let data = json!({"files":[{"path":"src","match_type":"directory","root":"/x"},{"path":"src/a b","root":"/x"},{"path":"src/a b","root":"/x"},{"path":"other","root":"/y"},{"path":"../outside","root":"/x"},{"path":"/abs","root":"/x"}]});
        assert_eq!(
            paths(&data, Some("/x")).unwrap(),
            json!(["src/", "src/a b"])
        );
        assert_eq!(
            paths(
                &json!({"data":[{"name":"a\nb"},{"name":"src/"},{"name":"a/../b"}]}),
                None
            )
            .unwrap(),
            json!(["src/"])
        );
    }
    #[test]
    fn only_completed_file_changes_cross_ipc() {
        let page = json!({"nextCursor":"older","data":[{"id":"turn","items":[
            {"type":"commandExecution","output":"secret"},
            {"type":"fileChange","status":"declined","changes":[{"path":"secret"}]},
            {"type":"fileChange","status":"completed","changes":[{"path":"a","kind":{"type":"update","move_path":"b"},"diff":"-a\n+b"},{"path":"big","diff":"x".repeat(100000)}]}
        ]}]});
        let result = changes(Engine::Codex, &page).unwrap();
        assert_eq!(result["cursor"], "older");
        assert_eq!(result["rows"][0]["destination"], "b");
        assert_eq!(result["rows"][0]["diff"], "-a\n+b");
        assert!(!result.to_string().contains("secret"));
        assert!(result["rows"][1]["diff"].is_null());
        assert_eq!(result["partial"], true);
        let old = changes(Engine::Agy, &json!({"data":[{"path":"a","title":"摘要"}]})).unwrap();
        assert!(old["rows"][0]["diff"].is_null());
    }
}
