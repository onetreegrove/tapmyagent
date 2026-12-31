// The client sends only fixed presets. Requirements are checked again on the
// socket that will submit the write, even if the picker was opened earlier.
use super::*;

const UNAVAILABLE: &str = "无法确认网关权限限制，请刷新权限或选择跟随会话";
const FORBIDDEN: &str = "当前网关不允许该权限模式，请重新选择";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) enum Mode {
    ReadOnly,
    Manual,
    Auto,
    Project,
    Full,
}

const MODES: [Mode; 5] = [
    Mode::ReadOnly,
    Mode::Manual,
    Mode::Auto,
    Mode::Project,
    Mode::Full,
];

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Permission {
    mode: Mode,
    #[serde(default)]
    confirm_full: bool,
}

impl Mode {
    fn fields(self) -> (&'static str, &'static str, &'static str) {
        match self {
            Self::ReadOnly => ("read-only", "never", "user"),
            Self::Manual => ("workspace-write", "on-request", "user"),
            Self::Auto => ("workspace-write", "on-request", "auto_review"),
            Self::Project => ("workspace-write", "never", "user"),
            Self::Full => ("danger-full-access", "never", "user"),
        }
    }

    fn allowed(self, rules: &Value) -> bool {
        let (sandbox, policy, reviewer) = self.fields();
        // Named-profile restrictions cannot be satisfied by assuming a
        // custom sandbox policy is equivalent to an allowed profile.
        rules["allowedPermissionProfiles"].is_null()
            && [
                ("allowedSandboxModes", sandbox),
                ("allowedApprovalPolicies", policy),
                ("allowedApprovalsReviewers", reviewer),
            ]
            .iter()
            .all(|(key, want)| {
                let allowed = &rules[*key];
                allowed.is_null()
                    || allowed
                        .as_array()
                        .is_some_and(|values| values.iter().any(|v| v == *want))
            })
    }

    pub(super) fn apply(self, params: &mut Value, new_thread: bool) {
        let (sandbox, policy, reviewer) = self.fields();
        params["approvalPolicy"] = json!(policy);
        params["approvalsReviewer"] = json!(reviewer);
        if new_thread {
            params["sandbox"] = json!(sandbox);
        } else {
            params["sandboxPolicy"] = match self {
                Self::ReadOnly => json!({"type":"readOnly","networkAccess":false}),
                Self::Full => json!({"type":"dangerFullAccess"}),
                _ => json!({"type":"workspaceWrite","networkAccess":false,"writableRoots":[],
                    "excludeTmpdirEnvVar":false,"excludeSlashTmp":false}),
            };
        }
    }
}

fn allowed(reply: &Value) -> Result<Vec<Mode>> {
    let rules = reply
        .get("requirements")
        .filter(|v| v.is_null() || v.is_object())
        .ok_or(UNAVAILABLE)?;
    Ok(MODES.into_iter().filter(|m| m.allowed(rules)).collect())
}

async fn requirements(ws: &mut Socket) -> Result<Vec<Mode>> {
    let reply = rpc(ws, 8, "configRequirements/read", json!({}))
        .await
        .map_err(|_| UNAVAILABLE)?;
    allowed(&reply)
}

impl Permission {
    pub(super) async fn check(self, ws: &mut Socket) -> Result<Mode> {
        if self.confirm_full != (self.mode == Mode::Full) {
            return Err("请重新确认完全放行的影响范围");
        }
        if !requirements(ws).await?.contains(&self.mode) {
            return Err(FORBIDDEN);
        }
        Ok(self.mode)
    }
}

// Never treat a requested preset as evidence of the effective permissions.
// Both resume/start and settings/updated report these fields, under different keys.
pub(super) fn effective(value: &Value) -> Value {
    let sandbox = value.get("sandboxPolicy").unwrap_or(&value["sandbox"]);
    let Some(kind) = sandbox["type"].as_str() else {
        return Value::Null;
    };
    let policy = &value["approvalPolicy"];
    let reviewer = &value["approvalsReviewer"];
    let profile = &value["activePermissionProfile"]["id"];
    let roots = sandbox["writableRoots"]
        .as_array()
        .map(Vec::len)
        .unwrap_or_default();
    let network = &sandbox["networkAccess"];
    let wire = match kind {
        "readOnly" => "read-only",
        "workspaceWrite" => "workspace-write",
        "dangerFullAccess" => "danger-full-access",
        _ => "custom",
    };
    let custom = kind != "dangerFullAccess"
        && (network != false
            || roots > 0
            || (kind == "workspaceWrite" && !sandbox["writableRoots"].is_array())
            || (kind == "workspaceWrite"
                && (sandbox["excludeTmpdirEnvVar"] != false
                    || sandbox["excludeSlashTmp"] != false))
            || profile.as_str().is_some_and(|s| !s.starts_with(':')));
    let mode = MODES.into_iter().find(|m| {
        let (s, p, r) = m.fields();
        !custom && s == wire && policy == p && (p == "never" || reviewer == r)
    });
    json!({"mode":mode,"sandbox":kind,"policy":policy.as_str(),"reviewer":reviewer.as_str(),
        "network":network.as_bool(),"roots":roots,"profile":profile.as_str()})
}

impl Client {
    pub(crate) async fn permission_options(&self, thread: Option<&str>) -> Result<Value> {
        let engine = self.codex_engine().await?;
        if thread.is_none() && !create::has(&engine, "thread.create") {
            return Err(NO_WRITE);
        }
        if let Some(id) = thread {
            let row = self.lookup_thread(id, false).await?;
            if !matches!(row["status"]["type"].as_str(), Some("idle" | "notLoaded")) {
                return Err("请等待当前轮次结束后再选择权限");
            }
        }
        timeout(DEADLINE, async {
            let mut ws = self.open_with_capabilities(ROUTE, true).await?;
            let current = if let Some(id) = thread {
                let reply = rpc(
                    &mut ws,
                    2,
                    "thread/resume",
                    json!({"threadId":id,"excludeTurns":true}),
                )
                .await?;
                if reply["thread"]["id"] != id || !ready(&reply["thread"]) {
                    return Err("当前会话不可输入，请刷新后重试");
                }
                effective(&reply)
            } else {
                Value::Null
            };
            let choices = requirements(&mut ws).await.ok();
            Ok(json!({"allowed":choices,"current":current}))
        })
        .await
        .map_err(|_| TIMEOUT)?
    }
}

impl Link {
    pub(crate) async fn choose_permission(&mut self, choice: Permission) -> Result<()> {
        let mode = timeout(DEADLINE, choice.check(&mut self.ws))
            .await
            .map_err(|_| UNAVAILABLE)??;
        self.permission = Some(mode);
        Ok(())
    }
    pub(crate) fn matches_permission(&self, choice: Permission) -> bool {
        self.effective["mode"] == json!(choice.mode)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn requirements_intersect_each_allowlist_and_fail_closed() {
        assert_eq!(allowed(&json!({"requirements":null})).unwrap(), MODES);
        assert!(allowed(&json!({})).is_err());
        assert!(allowed(&json!({"requirements":"invalid"})).is_err());
        for limits in [
            json!({"allowedPermissionProfiles":{"custom":true}}),
            json!({"allowedSandboxModes":[]}),
            json!({"allowedApprovalPolicies":false}),
        ] {
            assert!(allowed(&json!({"requirements":limits})).unwrap().is_empty());
        }
        assert_eq!(allowed(&json!({"requirements":{"allowedSandboxModes":["workspace-write"],"allowedApprovalPolicies":["on-request"],"allowedApprovalsReviewers":["user"]}})).unwrap(),[Mode::Manual]);
        assert!(
            serde_json::from_value::<Permission>(json!({"mode":"full","writableRoots":["/"]}))
                .is_err()
        );
        assert!(serde_json::from_value::<Permission>(json!({"mode":"arbitrary"})).is_err());
    }

    #[test]
    fn wire_formats_and_server_reports_are_distinct() {
        for mode in MODES {
            let mut creation = json!({});
            mode.apply(&mut creation, true);
            assert!(creation.get("sandboxPolicy").is_none());
            assert_eq!(creation["sandbox"], mode.fields().0);
            let mut turn = json!({"model":"alpha"});
            mode.apply(&mut turn, false);
            assert!(turn.get("sandbox").is_none());
            assert_eq!(turn["model"], "alpha");
            assert_eq!(effective(&turn)["mode"], json!(mode));
            creation["sandbox"] = turn["sandboxPolicy"].clone();
            assert_eq!(effective(&creation), effective(&turn));
        }
        let mut custom = json!({});
        Mode::Manual.apply(&mut custom, false);
        custom["sandboxPolicy"]["networkAccess"] = json!(true);
        assert!(effective(&custom)["mode"].is_null());
        custom["sandboxPolicy"]["networkAccess"] = json!(false);
        custom["sandboxPolicy"]["writableRoots"] = json!(["/private/work"]);
        assert!(effective(&custom)["mode"].is_null());
        assert!(!effective(&custom).to_string().contains("/private/work"));
        assert!(effective(&json!({})).is_null());
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_permissions() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut client = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"a".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        assert!(client.permission_options(Some("source")).await.is_err());
        client.device["role"] = json!("operator");
        let options = client.permission_options(Some("source")).await.unwrap();
        assert_eq!(options["allowed"], json!(["readOnly", "manual", "project"]));
        assert_eq!(options["current"]["mode"], "manual");
        let mut op = Operation::new(Engine::Codex, "source".into(), "permissions".into()).unwrap();
        let mut link = client.attach(&op, true).await.unwrap();
        let choice = |mode, confirm_full| Permission { mode, confirm_full };
        assert!(link
            .choose_permission(choice(Mode::Full, false))
            .await
            .is_err());
        assert_eq!(
            link.choose_permission(choice(Mode::Full, true)).await,
            Err(FORBIDDEN)
        );
        assert_eq!(
            link.choose_permission(choice(Mode::Auto, false)).await,
            Err(FORBIDDEN)
        );
        link.choose_permission(choice(Mode::ReadOnly, false))
            .await
            .unwrap();
        link.start(&mut op).await.unwrap();
        let channel = Channel::new(|_| Ok(()));
        let page = timeout(
            Duration::from_secs(4),
            link.follow(&mut op, &channel, false, &prompts::Inbox::default()),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(page["effectivePermission"]["mode"], "readOnly");
        let request: NewThread =
            serde_json::from_value(json!({"cwd":"/permission","permission":{"mode":"readOnly"}}))
                .unwrap();
        let (_, created) = client.create_codex(&request).await.unwrap();
        assert!(created.matches_permission(choice(Mode::ReadOnly, false)));
        assert!(!created.matches_permission(choice(Mode::Full, true)));
    }
}
