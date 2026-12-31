use super::*;
use project::clean;
const CODEX: &str = "/engines/codex";
const DENY: &str = "账号功能不可用，请检查设备角色和网关能力";
const INVALID: &str = "账号数据无效，请在 Mac 上核对";
const CHANGED: &str = "当前 Mac 的账号已变化，请刷新后重试";
const UNKNOWN: &str = "未能确认操作结果，请在 Mac 核对。不会自动重试";

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
pub(crate) enum Request {
    Read,
    Quota { force: bool },
    Usage,
    Login { method: String, key: Option<String> },
    Cancel { id: String },
    Logout,
    Reset,
    Notify { category: String },
}
impl Request {
    fn capability(&self, engine: Engine) -> Result<&'static str> {
        match (engine, self) {
            (Engine::Agy, Self::Quota { .. }) => Ok("desktop.quota"),
            (Engine::Agy, _) => Err(DENY),
            (_, Self::Read | Self::Quota { .. } | Self::Usage) => Ok("account.read"),
            (_, Self::Reset | Self::Notify { .. }) => Ok("account.credits"),
            _ => Ok("account.manage"),
        }
    }
    fn write(&self) -> bool {
        !matches!(self, Self::Read | Self::Quota { .. } | Self::Usage)
    }
    fn prepare(&self, account: &Value) -> Result<(&'static str, Value)> {
        match self {
            Self::Login { method, key } if account.is_null() => {
                let args = match (method.as_str(), key) {
                    ("apiKey", Some(k))
                        if !k.is_empty()
                            && k.len() <= 4096
                            && k.bytes().all(|c| c.is_ascii_graphic()) =>
                    {
                        json!({"type":"apiKey","apiKey":k})
                    }
                    ("chatgpt" | "chatgptDeviceCode", None) => json!({"type":method}),
                    _ => return Err("请检查登录方式与 API Key"),
                };
                Ok(("account/login/start", args))
            }
            Self::Cancel { id } if !id.is_empty() && id.len() <= 256 && clean(id) => {
                Ok(("account/login/cancel", json!({"loginId":id})))
            }
            Self::Logout if !account.is_null() => Ok(("account/logout", json!({}))),
            Self::Reset if account["type"] == "chatgpt" => Ok((
                "account/rateLimitResetCredit/consume",
                json!({"idempotencyKey":uuid::Uuid::new_v4().to_string()}),
            )),
            Self::Notify { category }
                if account["type"] == "chatgpt"
                    && matches!(category.as_str(), "credits" | "usage_limit") =>
            {
                Ok((
                    "account/sendAddCreditsNudgeEmail",
                    json!({"creditType":category}),
                ))
            }
            _ => Err(DENY),
        }
    }
}
fn short(v: &Value) -> Option<&str> {
    v.as_str()
        .filter(|s| !s.is_empty() && s.len() <= 320 && clean(s))
}
fn identity(reply: &Value) -> Result<Value> {
    let a = reply.get("account").ok_or(INVALID)?;
    if a.is_null() {
        return Ok(Value::Null);
    }
    Ok(
        json!({"type":short(&a["type"]).ok_or(INVALID)?,"email":short(&a["email"]),"plan":short(&a["planType"]),"workspace":short(&a["workspaceName"]),"userId":short(&reply["userId"])}),
    )
}
fn challenge(reply: &Value, method: &str) -> Result<Value> {
    if reply["type"] != method {
        return Err(UNKNOWN);
    }
    if method == "apiKey" {
        return Ok(json!({"status":"accepted"}));
    }
    let device = method == "chatgptDeviceCode";
    let raw = reply[if device { "verificationUrl" } else { "authUrl" }]
        .as_str()
        .filter(|s| s.len() <= 4096 && clean(s))
        .ok_or(UNKNOWN)?;
    let url = Url::parse(raw).map_err(|_| UNKNOWN)?;
    if url.scheme() != "https"
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port().is_some()
        || !matches!(
            url.host_str(),
            Some("auth.openai.com" | "chatgpt.com" | "auth0.openai.com")
        )
    {
        return Err("登录地址不受支持，请在 Mac 核对");
    }
    let code = if device {
        Some(short(&reply["userCode"]).ok_or(UNKNOWN)?)
    } else {
        None
    };
    Ok(json!({"id":short(&reply["loginId"]).ok_or(UNKNOWN)?,"url":url.as_str(),"code":code}))
}
fn usage(v: &Value) -> Result<Value> {
    let data = v.get("dailyUsageBuckets").ok_or(INVALID)?;
    let mut days = vec![];
    if !data.is_null() {
        for d in data.as_array().ok_or(INVALID)? {
            let date = short(&d["startDate"])
                .filter(|s| s.len() == 10 && s.bytes().all(|b| b.is_ascii_digit() || b == b'-'))
                .ok_or(INVALID)?;
            days.push(json!({"date":date,"tokens":d["tokens"].as_u64().ok_or(INVALID)?}));
        }
    }
    days.sort_by(|a, b| a["date"].as_str().cmp(&b["date"].as_str()));
    let first = days.len().saturating_sub(90);
    Ok(
        json!({"days":&days[first..],"partial":v["partial"]==true||first>0,"total":v["summary"]["lifetimeTokens"].as_u64()}),
    )
}
fn quota(v: &Value, desktop: bool) -> Result<Value> {
    let mut groups = vec![];
    let mut add = |fallback: &str, g: &Value| {
        let mut windows = vec![];
        for key in ["primary", "secondary"] {
            let w = &g[key];
            if let Some(used) = w["usedPercent"]
                .as_f64()
                .filter(|n| *n >= 0.0 && n.is_finite())
            {
                windows.push(json!({"used":used,"minutes":w["windowDurationMins"].as_u64(),"reset":w["resetsAt"].as_u64()}));
            }
        }
        let name = short(&g["limitName"])
            .or_else(|| short(&g["limitId"]))
            .unwrap_or(fallback);
        groups.push(json!({"name":name,"windows":windows,"balance":short(&g["credits"]["balance"]),"unlimited":g["credits"]["unlimited"]==true,"remaining":g["individualLimit"]["remainingPercent"].as_f64()}));
    };
    if let Some(map) = v["rateLimitsByLimitId"]
        .as_object()
        .filter(|m| !m.is_empty())
    {
        for (id, g) in map.iter().take(128) {
            add(id, g);
        }
    } else if v["rateLimits"].is_object() {
        add("Codex", &v["rateLimits"]);
    } else {
        return Err(INVALID);
    }
    Ok(json!({"groups":groups,"updated":v["updatedAt"].as_u64(),
        "resets":if desktop{None}else{v["rateLimitResetCredits"]["availableCount"].as_u64()},
        "history":if desktop{usage(&v["history"]).ok()}else{None}}))
}
impl Client {
    pub(super) async fn has_feature(&self, engine: Engine, cap: &str) -> Result<()> {
        if self.device["role"] != "operator" {
            return Err(DENY);
        }
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        if !catalog["engines"].as_array().is_some_and(|list| {
            list.iter().any(|e| {
                e["id"] == json!(engine)
                    && e["protocol"] == "agent-v1"
                    && (e["status"] == "online"
                        || (engine == Engine::Agy && e["status"] == "history"))
                    && e["capabilities"]
                        .as_array()
                        .is_some_and(|a| a.iter().any(|c| c == cap))
            })
        }) {
            return Err(DENY);
        }
        Ok(())
    }
    pub(super) async fn account_info(&self) -> Result<Value> {
        identity(
            &self
                .call(CODEX, "account/read", json!({"refreshToken":false}))
                .await?,
        )
    }
    async fn account(&self, engine: Engine, request: Request, previous: Value) -> Result<Value> {
        self.has_feature(engine, request.capability(engine)?)
            .await?;
        if let (Engine::Agy, Request::Quota { force }) = (engine, &request) {
            return quota(
                &self
                    .call("/engines/agy", "desktop/quota", json!({"force":force}))
                    .await?,
                true,
            );
        }
        let current = self.account_info().await?;
        if matches!(request, Request::Read) {
            return Ok(current);
        }
        if current != previous {
            return Err(CHANGED);
        }
        if !request.write() {
            if current["type"] != "chatgpt" {
                return Err(DENY);
            }
            let data = match request {
                Request::Quota { .. } => quota(
                    &self
                        .call(CODEX, "account/rateLimits/read", json!({}))
                        .await?,
                    false,
                )?,
                Request::Usage => usage(&self.call(CODEX, "account/usage/read", json!({})).await?)?,
                _ => return Err(DENY),
            };
            if self.account_info().await? != current {
                return Err(CHANGED);
            }
            return Ok(data);
        }
        if self.pending.is_some() {
            return Err("请先核对待处理消息");
        }
        let (method, args) = request.prepare(&current)?;
        let reply = match self.call(CODEX, method, args).await {
            Ok(v) if v.is_object() => v,
            Err(REVOKED) => return Err(REVOKED),
            Err(REJECTED) => return Err("Mac 拒绝了账号请求，请在桌面核对"),
            _ => return Err(UNKNOWN),
        };
        let status = match request {
            Request::Login { method, .. } => return challenge(&reply, &method),
            Request::Logout => "accepted",
            Request::Cancel { .. } | Request::Notify { .. } => {
                short(&reply["status"]).ok_or(UNKNOWN)?
            }
            Request::Reset => short(&reply["outcome"]).ok_or(UNKNOWN)?,
            _ => return Err(DENY),
        };
        Ok(json!({"status":status}))
    }
}

#[tauri::command]
pub(crate) async fn account_action(
    state: tauri::State<'_, crate::Session>,
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: String,
    engine: Engine,
    request: Request,
    previous: Value,
) -> std::result::Result<Value, Value> {
    let _gate = if request.write() {
        Some(
            writer
                .gate
                .try_write()
                .map_err(|_| read_failure("请先暂停跟踪或等待当前操作完成"))?,
        )
    } else {
        None
    };
    let c = state.lock().await.client(&profile).map_err(read_failure)?;
    c.account(engine, request, previous)
        .await
        .map_err(read_failure)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn account_fields_and_challenge_hosts_are_restricted() {
        assert!(Request::Logout.capability(Engine::Agy).is_err());
        assert!(Request::Logout.prepare(&Value::Null).is_err());
        let v = identity(&json!({"account":{"type":"apiKey","apiKey":"secret"},"token":"secret"}))
            .unwrap();
        assert!(!v.to_string().contains("secret"));
        let mut reply = json!({"type":"chatgptDeviceCode","loginId":"one","userCode":"QA","verificationUrl":"https://auth.openai.com/codex/device"});
        assert!(challenge(&reply, "chatgptDeviceCode").is_ok());
        for url in [
            "https://auth.openai.com.fake.test",
            "http://auth.openai.com",
            "https://example.com@chatgpt.com",
        ] {
            reply["verificationUrl"] = json!(url);
            assert!(challenge(&reply, "chatgptDeviceCode").is_err());
        }
    }
    #[test]
    fn agy_history_is_distinct_and_buckets_use_actual_duration() {
        let v=quota(&json!({"rateLimitsByLimitId":{"id":{"limitName":"model","primary":{"windowDurationMins":10080,"usedPercent":0},"secondary":{"windowDurationMins":300,"usedPercent":55}}},"rateLimitResetCredits":{"availableCount":3},"history":{"partial":true,"dailyUsageBuckets":[{"startDate":"2026-12-01","tokens":42}]}}),true).unwrap();
        assert!(v["resets"].is_null());
        assert_eq!(v["groups"][0]["windows"][0]["minutes"], 10080);
        assert_eq!(v["groups"][0]["windows"][1]["used"], 55.0);
        assert_eq!(v["history"]["days"][0]["tokens"], 42);
        assert_eq!(v["history"]["partial"], true);
    }
}
