use super::*;
use std::time::Instant;
#[derive(Deserialize)]
#[serde(rename_all = "camelCase", tag = "kind", deny_unknown_fields)]
pub(crate) enum Check {
    Current,
    Preflight {
        address: String,
        pem: String,
        proxy: Option<String>,
    },
}
fn cause(message: &str) -> Value {
    let category = proxy::category(message).unwrap_or(match message {
        REVOKED => "revoked",
        DENIED => "denied",
        "请在系统设置中允许访问本地网络"
        | UNREACHABLE
        | TCP_TIMEOUT
        | TIMEOUT
        | INTERRUPTED
        | TLS_INTERRUPTED
        | WS_INTERRUPTED
        | HANDSHAKE_TIMEOUT
        | INIT_INTERRUPTED => "network",
        TLS_INVALID | "证书格式无效" | "无效证书" | "只允许一份公开 PEM 证书" => {
            "certificate"
        }
        OVERLOADED | REJECTED => "service",
        _ => "configuration",
    });
    json!({"kind":category,"message":message})
}
impl Client {
    pub(super) async fn diagnose(&self, preflight: bool) -> Result<Value> {
        let start = Instant::now();
        if preflight {
            // Never present a pairing code or device token during preflight.
            timeout(Duration::from_secs(20), self.secure(&self.base))
                .await
                .map_err(|_| HANDSHAKE_TIMEOUT)??;
            return Ok(json!({"ms":start.elapsed().as_millis()}));
        }
        let result = timeout(Duration::from_secs(20), async {
            let mut ws = self.dial("/gateway", false).await?;
            wire_rpc(&mut ws, 2, "engines/list", json!({"diagnostics":true})).await
        })
        .await
        .unwrap_or(Err(TIMEOUT))?;
        let engines: Vec<_> = result["engines"]
            .as_array()
            .ok_or("网关协议不匹配")?
            .iter()
            .take(32)
            .map(|e| {
                let name = e["name"]
                    .as_str()
                    .or_else(|| e["id"].as_str())
                    .unwrap_or("未知引擎");
                let status = match e["status"].as_str() {
                    Some("online") => "online",
                    Some("history") => "history",
                    Some("offline") => "offline",
                    _ => "unknown",
                };
                json!({
                    "name": name.chars().take(64).collect::<String>(),
                    "status": status,
                    "supported": e["protocol"] == "agent-v1",
                    "id": e["id"].as_str().filter(|s| s.len() <= 64)
                })
            })
            .collect();
        let gateway = &result["gateway"];
        Ok(json!({
            "ms": start.elapsed().as_millis(),
            "engines": engines,
            "version": gateway["version"].as_str().filter(|s| s.len() <= 64),
            "uptime": gateway["uptime"].as_u64()
        }))
    }
}
#[tauri::command]
pub(crate) async fn diagnose_gateway(
    _app: tauri::AppHandle,
    state: tauri::State<'_, crate::Session>,
    profile: Option<String>,
    request: Check,
) -> std::result::Result<Value, Value> {
    let (client, preflight) = {
        let session = state.lock().await;
        session.check(profile.as_deref()).map_err(cause)?;
        match request {
            Check::Current => (
                session.current().ok_or_else(|| cause("请先配对"))?.clone(),
                false,
            ),
            Check::Preflight {
                address,
                pem,
                proxy,
            } => {
                let mut c = Client::with_credential(&address, String::new(), &pem, Value::Null)
                    .map_err(cause)?;
                c.set_proxy(session.resolve_proxy(proxy.as_deref()).map_err(cause)?);
                (c, true)
            }
        }
    };
    #[cfg(target_os = "android")]
    crate::android(&_app)
        .run_mobile_plugin_async::<()>("authorize", json!({}))
        .await
        .map_err(|_| cause("请在系统设置中允许访问本地网络"))?;
    client.diagnose(preflight).await.map_err(cause)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recovery_distinguishes_auth_trust_network_and_load() {
        for (message, kind) in [
            (REVOKED, "revoked"),
            (DENIED, "denied"),
            (TLS_INVALID, "certificate"),
            (TLS_INTERRUPTED, "network"),
            (UNREACHABLE, "network"),
            (OVERLOADED, "service"),
            ("网关协议不匹配", "configuration"),
        ] {
            assert_eq!(cause(message)["kind"], kind);
        }
        assert!(serde_json::from_value::<Check>(json!({
            "kind":"preflight","address":"wss://host","pem":"","code":"unused"
        }))
        .is_err());
    }
}
