// Project reads are operator-only. The WebView can choose a thread, never a search root.
use super::*;

const CODEX: &str = "/engines/codex";
const AGY: &str = "/engines/agy";
const UNAVAILABLE: &str = "该会话暂不支持此操作，请刷新";
const INVALID: &str = "项目响应不完整，请重试";

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase", deny_unknown_fields)]
pub(crate) enum Query {
    Runtime { cursor: Option<String> },
    Agents,
    Terminals,
    Slash { query: String },
    File { path: String },
    Paths { query: String },
    Changes { cursor: Option<String> },
}

pub(super) fn clean(s: &str) -> bool {
    !s.chars()
        .any(|c| c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

const LIMIT: u64 = 8 * 1024 * 1024;
fn file_result(path: &str, v: Value) -> Result<Value> {
    use base64::{engine::general_purpose::STANDARD, Engine as _};
    let raw = v["dataBase64"]
        .as_str()
        .filter(|s| s.len() <= 11_184_812)
        .ok_or(INVALID)?;
    let bytes = STANDARD.decode(raw).map_err(|_| INVALID)?;
    if bytes.len() as u64 > LIMIT {
        return Err("文件超过预览限制 8 MiB");
    }
    let mime = if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        "image/png"
    } else if bytes.starts_with(&[255, 216, 255]) {
        "image/jpeg"
    } else if bytes.starts_with(b"GIF89a") || bytes.starts_with(b"GIF87a") {
        "image/gif"
    } else if bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP") {
        "image/webp"
    } else if !bytes.contains(&0) && std::str::from_utf8(&bytes).is_ok() {
        "text/plain"
    } else {
        "application/octet-stream"
    };
    let name = file_name(path)?;
    Ok(json!({"name":name,"mime":mime,"size":bytes.len(),"data":raw,"digest":file_digest(&bytes)}))
}

pub(super) fn file_digest(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    format!("{:x}", Sha256::digest(bytes))
}

pub(super) fn file_name(path: &str) -> Result<&str> {
    if path.len() > 4096
        || !clean(path)
        || path.contains('\\')
        || path.starts_with("//")
        || path.split('/').any(|p| p.starts_with('.'))
    {
        return Err("文件路径无效");
    }
    path.rsplit('/')
        .next()
        .filter(|s| !s.is_empty() && s.len() <= 240 && s.trim() == *s)
        .ok_or("文件名无效")
}

fn paths(response: &Value, root: Option<&str>) -> Result<Value> {
    let rows = response[if root.is_some() { "files" } else { "data" }]
        .as_array()
        .ok_or(INVALID)?;
    let mut names = Vec::new();
    for row in rows {
        let (Some(path), dir) = (
            match root {
                Some(cwd) => {
                    let root = cwd.trim_end_matches('/');
                    if !row["root"].is_null()
                        && row["root"].as_str().map(|v| v.trim_end_matches('/')) != Some(root)
                    {
                        continue;
                    }
                    row["path"].as_str().and_then(|path| {
                        if path.starts_with('/') {
                            path.strip_prefix(root)?.strip_prefix('/')
                        } else {
                            Some(path)
                        }
                    })
                }
                None => row["name"].as_str(),
            },
            row["match_type"] == "directory" || row["matchType"] == "directory",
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

fn directory_names(page: &Value, query: &str) -> Result<Value> {
    let needle = query.to_lowercase();
    let mut names = vec![];
    for entry in page["entries"].as_array().ok_or(INVALID)? {
        let Some(name) = entry["fileName"].as_str() else {
            continue;
        };
        if name.is_empty()
            || name.starts_with('.')
            || name.len() > 1024
            || !clean(name)
            || name.contains(['/', '\\'])
            || !name.to_lowercase().contains(&needle)
        {
            continue;
        }
        if entry["isDirectory"] == true {
            names.push((false, format!("{name}/")));
        } else if entry["isFile"] == true {
            names.push((true, name.to_owned()));
        }
    }
    names.sort_unstable();
    names.dedup();
    Ok(Value::Array(
        names
            .into_iter()
            .take(24)
            .map(|(_, name)| Value::String(name))
            .collect(),
    ))
}

fn changes(engine: Engine, page: &Value) -> Result<Value> {
    let mut rows = Vec::new();
    let mut remaining = 256 * 1024usize;
    let mut partial = false;
    let mut push = |file: &Value, label: String, turn: Option<&str>| {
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
        rows.push(json!({"turn":turn,"path":path,"label":label,"diff":diff,"destination":dest}));
    };
    let data = page["data"].as_array().ok_or(INVALID)?;
    for row in data {
        if engine == Engine::Agy {
            let label = row["title"]
                .as_str()
                .filter(|v| v.len() < 512)
                .unwrap_or("文件变更");
            push(row, label.to_owned(), None);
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
                    row["id"].as_str(),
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
    pub(super) async fn project_access(
        &self,
        engine: Engine,
        thread: &str,
        cap: &str,
    ) -> Result<bool> {
        if self.device["role"] != "operator" || thread.is_empty() || thread.len() > 128 {
            return Err(UNAVAILABLE);
        }
        let catalog = self
            .browse_rpc("/gateway", "engines/list", json!({}))
            .await?;
        let entry = catalog["engines"]
            .as_array()
            .and_then(|rows| {
                rows.iter().find(|e| {
                    e["id"] == json!(engine)
                        && (e["status"] == "online"
                            || (cap == "desktop.inspect" && e["status"] == "history"))
                        && e["protocol"] == "agent-v1"
                        && e["capabilities"]
                            .as_array()
                            .is_some_and(|caps| caps.iter().any(|c| c == cap))
                })
            })
            .ok_or(UNAVAILABLE)?;
        Ok(entry["capabilities"]
            .as_array()
            .unwrap()
            .iter()
            .any(|c| c == "file.download"))
    }
    async fn suggest_paths(&self, engine: Engine, thread: &str, query: &str) -> Result<Value> {
        if query.encode_utf16().count() > 128 || !clean(query) {
            return Err("文件名最多 128 个字符");
        }
        if engine == Engine::Agy {
            self.project_access(engine, thread, "input.paths").await?;
            let needle = if query.is_empty() { "." } else { query };
            let page = self
                .browse_rpc(
                    AGY,
                    "input/paths",
                    json!({"threadId":thread,"query":needle}),
                )
                .await?;
            return paths(&page, None);
        }
        self.project_access(engine, thread, "input.files").await?;
        // Resolve the root on the authenticated route, never from the WebView.
        let listing = self
            .browse_rpc(
                CODEX,
                "thread/list",
                json!({"archived":false,"includedThreadIds":[thread],"limit":1}),
            )
            .await?;
        let cwd = listing["data"]
            .as_array()
            .and_then(|rows| {
                rows.iter()
                    .find(|r| r["id"] == thread && r["archived"] != true)
            })
            .and_then(|row| row["cwd"].as_str())
            .filter(|s| s.starts_with('/') && s.len() > 1 && clean(s))
            .ok_or(UNAVAILABLE)?;
        if !query.is_empty() {
            match self
                .browse_rpc(
                    CODEX,
                    "fuzzyFileSearch",
                    json!({"roots":[cwd],"query":query}),
                )
                .await
            {
                Ok(page) => {
                    let matches = paths(&page, Some(cwd))?;
                    if matches.as_array().is_some_and(|rows| !rows.is_empty()) {
                        return Ok(matches);
                    }
                }
                Err(REJECTED) => (),
                Err(e) => return Err(e),
            }
        }
        // Codex returns no fuzzy matches for an empty query. Show the actual
        // top level on '@', including directories omitted by fuzzy indexing.
        let page = self
            .browse_rpc(CODEX, "fs/readDirectory", json!({"path":cwd}))
            .await?;
        directory_names(&page, query)
    }

    pub(crate) async fn project(
        &self,
        engine: Engine,
        thread: String,
        request: Query,
    ) -> Result<Value> {
        let cap = match (&request, engine) {
            (Query::Terminals, Engine::Agy) => return Err(UNAVAILABLE),
            (Query::Terminals | Query::Runtime { .. } | Query::Agents, Engine::Codex) => {
                "runtime.full"
            }
            (Query::Runtime { .. } | Query::Agents, Engine::Agy) => "desktop.inspect",
            (Query::Slash { .. }, Engine::Agy) => "input.slashSkills",
            (Query::Slash { .. }, _) => return Err(UNAVAILABLE),
            (Query::File { .. }, Engine::Codex) => "activity.file",
            (Query::File { .. }, Engine::Agy) => "desktop.files",
            (Query::Paths { query }, _) => {
                return timeout(
                    Duration::from_secs(9),
                    self.suggest_paths(engine, &thread, query),
                )
                .await
                .map_err(|_| TIMEOUT)?
            }
            (Query::Changes { .. }, Engine::Codex) => "runtime.full",
            (Query::Changes { .. }, Engine::Agy) => "desktop.inspect",
        };
        self.project_access(engine, &thread, cap).await?;
        match request {
            Query::Runtime { cursor } => self.runtime(engine, &thread, cursor).await,
            Query::Agents => self.agents(engine, &thread).await,
            Query::Terminals => self.terminals(&thread).await,
            Query::Slash { query } => {
                if query.encode_utf16().count() > 128 || !clean(&query) || query.contains('/') {
                    return Err(INVALID);
                }
                let page = self
                    .call(
                        AGY,
                        "input/slashSkills",
                        json!({"threadId":thread,"query":query}),
                    )
                    .await?;
                Ok(Value::Array(
                    page["data"]
                        .as_array()
                        .ok_or(INVALID)?
                        .iter()
                        .filter_map(|v| v["name"].as_str())
                        .filter(|v| !v.is_empty() && v.len() <= 256 && clean(v) && !v.contains('/'))
                        .take(24)
                        .map(|v| json!(format!("/{v}")))
                        .collect(),
                ))
            }
            Query::File { path } => {
                file_name(&path)?;
                let result = if engine == Engine::Codex {
                    self.call(
                        CODEX,
                        "activity/file",
                        json!({"threadId":thread,"path":path}),
                    )
                    .await?
                } else {
                    let target = if path.starts_with('/') {
                        path.clone()
                    } else {
                        format!("/__agy_project__/{path}")
                    };
                    let params = json!({"threadId":thread,"path":target});
                    let meta = self.call(AGY, "fs/getMetadata", params.clone()).await?;
                    if meta["isFile"] != true
                        || meta["isSymlink"] != false
                        || meta["sizeBytes"].as_u64().is_none_or(|n| n > LIMIT)
                    {
                        return Err("文件不可预览或超过 8 MiB");
                    }
                    self.call(AGY, "fs/readFile", params).await?
                };
                file_result(&path, result)
            }
            Query::Paths { .. } => unreachable!("paths handled before other project operations"),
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
    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_mentions() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut client = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        let query = |q: &str| Query::Paths { query: q.into() };
        assert!(client
            .project(Engine::Codex, "mentions".into(), query(""))
            .await
            .is_err());
        client.device["role"] = json!("operator");
        for (q, expected) in [
            ("", json!(["client/"])),
            ("client", json!(["client/src"])),
            ("absent", json!([])),
        ] {
            assert_eq!(
                client
                    .project(Engine::Codex, "mentions".into(), query(q))
                    .await
                    .unwrap(),
                expected
            );
        }
    }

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
    fn mention_matches_relative_and_absolute_paths_only_within_project() {
        let page = json!({"files":[{"root":"/work/","path":"/work/client","matchType":"directory"},
        {"path":"client/src"},{"path":"/work-other/bad"},{"path":"a","root":"/other"}]});
        assert_eq!(
            paths(&page, Some("/work")).unwrap(),
            json!(["client/", "client/src"])
        );
        let listing = json!({"entries":[{"fileName":"a.txt","isFile":true},{"fileName":"client","isDirectory":true},
        {"fileName":".git","isDirectory":true},{"fileName":"../bad","isFile":true},{"fileName":"link"}]});
        assert_eq!(
            directory_names(&listing, "").unwrap(),
            json!(["client/", "a.txt"])
        );
        assert_eq!(
            directory_names(&listing, "CLI").unwrap(),
            json!(["client/"])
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

#[cfg(test)]
mod preview_tests {
    use super::*;
    #[test]
    fn preview_uses_content_and_never_trusts_the_file_extension() {
        let data = json!({"dataBase64":"SGk="});
        assert_eq!(
            file_result("a/b.png", data.clone()).unwrap()["mime"],
            "text/plain"
        );
        assert!(file_result("p/.hidden", data).is_err());
        assert!(file_result("a", json!({"dataBase64":"!"})).is_err());
        assert_eq!(
            file_result("a.txt", json!({"dataBase64":"iVBORw0KGgo="})).unwrap()["mime"],
            "image/png"
        );
    }
}
