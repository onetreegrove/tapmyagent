use super::*;
use crate::connection::project::clean;

const CHANGED: &str = "会话已变化或不在当前列表，请刷新后核对";
const UNKNOWN_CHANGE: &str = "未确认操作结果，请刷新最近和归档列表核对。不会自动重试。";

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase", deny_unknown_fields)]
pub(crate) enum Change {
    Rename {
        name: String,
        previous: Option<String>,
    },
    Archive,
    Restore,
}

impl Change {
    fn prepare(&self, thread: &str) -> Result<(&'static str, Value)> {
        if thread.trim().is_empty() || thread.len() > 128 || !clean(thread) {
            return Err(CHANGED);
        }
        let params = json!({"threadId":thread});
        match self {
            Self::Rename { name, .. } => {
                let name = name.trim();
                if name.is_empty() || name.encode_utf16().count() > 256 || !clean(name) {
                    return Err("请填写 1 至 256 个字符的单行会话名称");
                }
                Ok(("thread/name/set", json!({"threadId":thread,"name":name})))
            }
            Self::Archive => Ok(("thread/archive", params)),
            Self::Restore => Ok(("thread/unarchive", params)),
        }
    }
    fn archived(&self) -> bool {
        matches!(self, Self::Restore)
    }
    fn check(&self, row: &Value) -> Result<()> {
        if !matches!(row["status"]["type"].as_str(), Some("idle" | "notLoaded")) {
            return Err("会话仍在运行或状态异常，请稍后刷新");
        }
        if let Self::Rename { previous, .. } = self {
            if row["name"].as_str().unwrap_or("").trim() != previous.as_deref().unwrap_or("").trim()
            {
                return Err(CHANGED);
            }
        }
        Ok(())
    }
    fn applied(&self, row: &Value) -> bool {
        match self {
            Self::Rename { name, .. } => row["name"] == name.trim(),
            _ => true,
        }
    }
}

impl Client {
    pub(super) async fn lookup_thread(&self, thread: &str, archived: bool) -> Result<Value> {
        let page = self
            .call(
                ROUTE,
                "thread/list",
                json!({"archived":archived,"includedThreadIds":[thread],"limit":1}),
            )
            .await?;
        page["data"]
            .as_array()
            .and_then(|rows| rows.iter().find(|t| t["id"] == thread))
            .cloned()
            .ok_or(CHANGED)
    }

    pub(crate) async fn change_thread(&self, thread: &str, change: Change) -> Result<()> {
        let (method, params) = change.prepare(thread)?;
        if self
            .pending
            .as_ref()
            .is_some_and(|op| op.engine == Engine::Codex && op.thread == thread)
        {
            return Err("请先核对这条会话的发送结果");
        }
        self.codex_engine().await?;
        let row = self.lookup_thread(thread, change.archived()).await?;
        change.check(&row)?;
        self.release_idle(thread);
        let mut ws = timeout(DEADLINE, self.open(ROUTE))
            .await
            .map_err(|_| TIMEOUT)??;
        match timeout(DEADLINE, ws.request(method, params)).await {
            Ok(Ok(reply))
                if reply.is_object() && (!change.archived() || reply["thread"]["id"] == thread) =>
            {
                Ok(())
            }
            Ok(Err(REVOKED)) => Err(REVOKED),
            Ok(Err(REJECTED)) => Err("Codex 拒绝操作，请刷新会话后再试"),
            // Never replay a write after an ambiguous transport error. Verify
            // the expected state via a separate, scoped read of the same id.
            _ => match self
                .lookup_thread(thread, matches!(change, Change::Archive))
                .await
            {
                Ok(row) if change.applied(&row) => Ok(()),
                Err(REVOKED) => Err(REVOKED),
                _ => Err(UNKNOWN_CHANGE),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_action_scope_and_title_validation() {
        for name in [" ", "a\nb", "a\u{202e}b", &"a".repeat(257)] {
            assert!(Change::Rename {
                name: name.into(),
                previous: None
            }
            .prepare("q")
            .is_err());
        }
        assert!(Change::Archive.prepare("").is_err());
        assert!(serde_json::from_value::<Change>(json!({"kind":"delete"})).is_err());
        let change = Change::Rename {
            name: "  new title ".into(),
            previous: Some("old".into()),
        };
        assert_eq!(
            change.prepare("q").unwrap(),
            (
                "thread/name/set",
                json!({"name":"new title","threadId":"q"})
            )
        );
        assert!(change
            .check(&json!({"name":"other","status":{"type":"idle"}}))
            .is_err());
        assert!(Change::Archive
            .check(&json!({"status":{"type":"active"}}))
            .is_err());
        assert!(Change::Restore
            .check(&json!({"status":{"type":"notLoaded"}}))
            .is_ok());
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_manage() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut c = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        assert!(c.change_thread("manage", Change::Archive).await.is_err());
        c.device["role"] = json!("operator");
        c.pending = Some(Operation::new(Engine::Codex, "manage".into(), "pending".into()).unwrap());
        assert!(c.change_thread("manage", Change::Archive).await.is_err());
        c.pending = None;
        assert!(c.change_thread("missing", Change::Restore).await.is_err());
        assert_eq!(
            c.change_thread(
                "manage",
                Change::Rename {
                    name: "new".into(),
                    previous: Some("stale".into())
                }
            )
            .await,
            Err(CHANGED)
        );
        c.change_thread(
            "manage",
            Change::Rename {
                name: "new".into(),
                previous: Some("old".into()),
            },
        )
        .await
        .unwrap();
        // Rename and archive both lose their replies. An unrelated id or a
        // missing destination must never be taken as confirmation.
        assert_eq!(
            c.change_thread(
                "manage",
                Change::Rename {
                    name: "unknown".into(),
                    previous: Some("new".into())
                }
            )
            .await,
            Err(UNKNOWN_CHANGE)
        );
        c.change_thread("manage", Change::Archive).await.unwrap();
        assert_eq!(
            c.change_thread("manage", Change::Archive).await,
            Err(CHANGED)
        );
        c.change_thread("manage", Change::Restore).await.unwrap();
        assert_eq!(
            c.lookup_thread("manage", false).await.unwrap()["name"],
            "new"
        );
    }
}
