// Use the same interactive socket from thread/start through the first turn.
// A new thread may not yet be resumable until its first input is accepted.
use super::*;
use crate::connection::project::clean;
use std::collections::HashSet;

pub(crate) const CREATE_UNKNOWN: &str =
    "未确认新会话的创建结果。首条消息未发送，请先在 Mac 或刷新会话列表核对。";
const INVALID_DIRECTORY: &str = "请检查 Mac 上的目录是否存在且可以访问";
const INVALID_PROJECT: &str = "项目目录已变化，请重新选择或输入工作目录";
const UNAVAILABLE: &str = "当前网关不支持新建 Codex 会话，请刷新";
const INVALID_LIST: &str = "无法读取完整项目列表，可手动填写工作目录";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct NewThread {
    cwd: String,
    project_id: Option<String>,
    pub(crate) permission: Option<Permission>,
}

fn directory(path: &str) -> bool {
    path.starts_with('/')
        && path.len() <= 4096
        && clean(path)
        && path.split('/').all(|part| !matches!(part, "." | ".."))
}

pub(super) fn has(engine: &Value, cap: &str) -> bool {
    engine["capabilities"]
        .as_array()
        .is_some_and(|caps| caps.iter().any(|c| c == cap))
}

fn roots(page: &Value, result: &mut Vec<Value>) -> Result<()> {
    for project in page["data"].as_array().ok_or(INVALID_LIST)? {
        let id = project["id"]
            .as_str()
            .filter(|id| !id.is_empty() && id.len() <= 256 && clean(id))
            .ok_or(INVALID_LIST)?;
        let name = project["name"].as_str().filter(|s| clean(s)).unwrap_or("");
        for root in project["roots"].as_array().ok_or(INVALID_LIST)? {
            if let Some(cwd) = root["path"].as_str().filter(|s| directory(s)) {
                result.push(json!({"cwd":cwd, "projectId":id, "name":name}));
            }
        }
    }
    Ok(())
}

impl NewThread {
    fn params(&self) -> Result<Value> {
        if !directory(&self.cwd) {
            return Err(INVALID_DIRECTORY);
        }
        let mut params =
            json!({"cwd":self.cwd,"historyMode":"paginated","serviceName":"tapmyagent"});
        if let Some(id) = &self.project_id {
            if id.is_empty() || id.len() > 256 || !clean(id) {
                return Err(INVALID_PROJECT);
            }
            params["projectId"] = json!(id);
        }
        Ok(params)
    }

    fn confirmed(&self, response: &Value) -> Result<String> {
        let thread = &response["thread"];
        let id = thread["id"]
            .as_str()
            .filter(|s| !s.trim().is_empty() && s.len() <= 128 && clean(s))
            .ok_or(CREATE_UNKNOWN)?;
        if thread["cwd"] != self.cwd
            || self
                .project_id
                .as_ref()
                .is_some_and(|project| thread["projectId"] != *project)
            || thread["historyMode"] != "paginated"
            || !ready(thread)
        {
            return Err(CREATE_UNKNOWN);
        }
        Ok(id.to_owned())
    }
}

impl Client {
    pub(crate) async fn codex_projects(&self) -> Result<Vec<Value>> {
        let engine = self.codex_engine().await?;
        if !has(&engine, "thread.create") || !has(&engine, "project.list") {
            return Err(UNAVAILABLE);
        }
        timeout(DEADLINE, async {
            let mut ws = self.open(ROUTE).await?;
            let mut params = json!({"limit":100,"sortKey":"recencyAt","sortDirection":"desc"});
            let mut seen = HashSet::new();
            let mut result = Vec::new();
            for id in 2..34 {
                let page = rpc(&mut ws, id, "project/list", params.clone()).await?;
                roots(&page, &mut result)?;
                if page["nextCursor"].is_null() {
                    return Ok(result);
                }
                let cursor = page["nextCursor"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .ok_or(INVALID_LIST)?;
                if !seen.insert(cursor.to_owned()) {
                    return Err(INVALID_LIST);
                }
                params["cursor"] = json!(cursor);
            }
            Err(INVALID_LIST)
        })
        .await
        .map_err(|_| TIMEOUT)?
    }

    pub(crate) async fn create_codex(&self, request: &NewThread) -> Result<(String, Link)> {
        let mut params = request.params()?;
        if self.pending.is_some() {
            return Err("请先核对上次发送的结果");
        }
        let engine = self.codex_engine().await?;
        if !has(&engine, "thread.create")
            || (request.project_id.is_some() && !has(&engine, "project.list"))
        {
            return Err(UNAVAILABLE);
        }
        let mut ws = timeout(DEADLINE, async {
            let mut ws = self.open_with_capabilities(ROUTE, true).await?;
            let meta = rpc(&mut ws, 5, "fs/getMetadata", json!({"path":request.cwd}))
                .await
                .map_err(|e| if e == REJECTED { INVALID_DIRECTORY } else { e })?;
            if meta["isDirectory"] != true {
                return Err(INVALID_DIRECTORY);
            }
            if let Some(permission) = request.permission {
                permission.check(&mut ws).await?.apply(&mut params, true);
            }
            Ok(ws)
        })
        .await
        .map_err(|_| TIMEOUT)??;
        // From here on, transport failures cannot be retried as reads.
        let reply = match timeout(DEADLINE, rpc(&mut ws, 2, "thread/start", params)).await {
            Ok(Ok(value)) => value,
            Ok(Err(REVOKED)) => return Err(REVOKED),
            Ok(Err(REJECTED)) => return Err("Codex 拒绝创建，请检查工作目录和项目权限"),
            _ => return Err(CREATE_UNKNOWN),
        };
        let id = request.confirmed(&reply)?;
        Ok((
            id,
            Link {
                refs: vec![],
                files: vec![],
                ws,
                permission: None,
                effective: permissions::effective(&reply),
                page: Value::Null,
                early: Default::default(),
            },
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn new(cwd: &str) -> NewThread {
        NewThread {
            cwd: cwd.into(),
            project_id: None,
            permission: None,
        }
    }

    #[test]
    fn exact_directory_and_project_are_required_before_sending() {
        for unsafe_path in [
            "",
            "relative",
            "~/work",
            "/work/../other",
            "/test\n",
            "/doc\u{202e}s",
        ] {
            assert!(new(unsafe_path).params().is_err());
        }
        let mut request = new("/work space");
        assert_eq!(
            request.params().unwrap(),
            json!({"cwd":"/work space","historyMode":"paginated","serviceName":"tapmyagent"})
        );
        request.project_id = Some("one".into());
        assert_eq!(request.params().unwrap()["projectId"], "one");
        let response = json!({"thread":{"id":"created","projectId":"one","cwd":"/work space","historyMode":"paginated","canAcceptDirectInput":true,"status":{"type":"idle"}}});
        assert_eq!(request.confirmed(&response).unwrap(), "created");
        for (field, value) in [
            ("id", json!("")),
            ("projectId", json!("two")),
            ("cwd", json!("/other")),
            ("historyMode", Value::Null),
            ("canAcceptDirectInput", json!(false)),
            ("status", json!({"type":"active"})),
        ] {
            let mut wrong = response.clone();
            wrong["thread"][field] = value;
            assert_eq!(request.confirmed(&wrong), Err(CREATE_UNKNOWN));
        }
    }

    #[test]
    fn distinct_projects_may_share_roots() {
        let mut list = vec![];
        roots(
            &json!({"data":[
                {"id":"a","roots":[{"path":"/same"},{"path":"/another"}]},
                {"id":"b","roots":[{"path":"/same"},{"path":"unsafe"}]}
            ]}),
            &mut list,
        )
        .unwrap();
        assert_eq!(list.len(), 3);
        assert_eq!(list[0]["projectId"], "a");
        assert_eq!(list[2]["projectId"], "b");
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_create() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut client = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"), "pem":pem,
            "device":{"id":"c".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        assert!(client.create_codex(&new("/work")).await.is_err());
        assert!(client.codex_projects().await.is_err());
        client.device["role"] = json!("operator");
        client.pending =
            Some(Operation::new(Engine::Codex, "old".into(), "pending".into()).unwrap());
        assert!(client.create_codex(&new("/work")).await.is_err());
        client.pending = None;
        let projects = client.codex_projects().await.unwrap();
        assert_eq!(projects.len(), 2);
        assert_eq!(projects[1]["cwd"], "/work");
        assert!(matches!(
            client.create_codex(&new("/missing")).await,
            Err(INVALID_DIRECTORY)
        ));
        assert!(matches!(
            client.create_codex(&new("/lost")).await,
            Err(CREATE_UNKNOWN)
        ));
        let mut request = new("/work");
        request.project_id = Some("p".into());
        let (thread, mut link) = client.create_codex(&request).await.unwrap();
        let mut op = Operation::new(Engine::Codex, thread, "first".into()).unwrap();
        link.start(&mut op).await.unwrap();
        assert_eq!(op.turn_id.as_deref(), Some("first-turn"));
        let channel = Channel::new(|_| Ok(()));
        let page = timeout(
            Duration::from_secs(5),
            link.follow(&mut op, &channel, false, &prompts::Inbox::default()),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(page["data"][0]["status"], "completed");
    }
}
