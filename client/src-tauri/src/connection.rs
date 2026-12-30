use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::sync::Arc;
use tokio::{
    net::TcpStream,
    time::{timeout, Duration},
};
use tokio_rustls::{
    rustls::{
        pki_types::{pem::PemObject, CertificateDer, ServerName},
        ClientConfig, RootCertStore,
    },
    TlsConnector,
};
use tokio_tungstenite::{
    client_async,
    tungstenite::{client::IntoClientRequest, Message},
};
use url::Url;

pub(super) type Result<T> = std::result::Result<T, &'static str>;

pub(super) struct Client {
    base: Url,
    token: String,
    tls: Arc<ClientConfig>,
}

impl Client {
    fn new(address: &str, code: String, pem: &str) -> Result<Self> {
        let base = Url::parse(address).map_err(|_| "地址无效")?;
        if base.scheme() != "wss"
            || base.host().is_none()
            || !base.username().is_empty()
            || base.password().is_some()
            || base.path() != "/"
            || base.query().is_some()
            || base.fragment().is_some()
        {
            return Err("请填写 WSS 根地址");
        }
        if code.len() != 32 || !code.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err("请输入 32 位配对码");
        }
        let mut roots = RootCertStore::empty();
        if pem.trim().is_empty() {
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned())
        } else {
            if pem.contains("PRIVATE KEY") || pem.matches("BEGIN CERTIFICATE").count() != 1 {
                return Err("只允许一份公开 PEM 证书");
            }
            roots
                .add(CertificateDer::from_pem_slice(pem.as_bytes()).map_err(|_| "证书格式无效")?)
                .map_err(|_| "无效证书")?;
        }
        let tls = ClientConfig::builder_with_provider(Arc::new(
            tokio_rustls::rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .map_err(|_| "TLS 配置失败")?
        .with_root_certificates(roots)
        .with_no_client_auth();
        Ok(Self {
            base,
            token: code,
            tls: Arc::new(tls),
        })
    }

    async fn call(&self, route: &str, method: &str, params: Value) -> Result<Value> {
        timeout(Duration::from_secs(20), self.request(route, method, params))
            .await
            .map_err(|_| "网关响应超时，请刷新重试")?
    }
    async fn request(&self, route: &str, method: &str, params: Value) -> Result<Value> {
        let mut url = self.base.clone();
        url.set_path(route);
        let host = url
            .host_str()
            .ok_or("缺少主机")?
            .trim_matches(['[', ']'])
            .to_owned();
        let tcp = TcpStream::connect((host.as_str(), url.port_or_known_default().unwrap_or(443)))
            .await
            .map_err(|_| "无法连接网关，请检查地址和网络")?;
        let tls = TlsConnector::from(self.tls.clone())
            .connect(ServerName::try_from(host).map_err(|_| "主机名无效")?, tcp)
            .await
            .map_err(|_| "TLS 验证失败，请核对域名和证书")?;
        let mut request = url.as_str().into_client_request().map_err(|_| "地址无效")?;
        request.headers_mut().insert(
            "authorization",
            format!("Bearer {}", self.token)
                .parse()
                .map_err(|_| "凭据格式错误")?,
        );
        let (mut ws, _) = client_async(request, tls)
            .await
            .map_err(|_| "握手失败，请检查配对码或设备权限")?;
        for (id, name, args) in [
            (
                1,
                "initialize",
                json!({"clientInfo":{"name":"tapmyagent_preview","version":"0.1.0"},"capabilities":{"experimentalApi":true}}),
            ),
            (2, method, params),
        ] {
            ws.send(Message::Text(
                json!({"id":id,"method":name,"params":args}).to_string(),
            ))
            .await
            .map_err(|_| "请求发送失败")?;
            loop {
                let frame = ws
                    .next()
                    .await
                    .ok_or("连接已关闭")?
                    .map_err(|_| "连接中断")?;
                let Message::Text(raw) = frame else { continue };
                let reply: Value = serde_json::from_str(&raw).map_err(|_| "响应无效")?;
                if reply["id"] != id || reply.get("method").is_some() {
                    continue;
                }
                let result = reply
                    .get("result")
                    .ok_or("请求被拒绝，请检查引擎状态和权限")?;
                if id == 2 {
                    let _ = ws.close(None).await;
                    return Ok(result.clone());
                }
                let valid = if let Some(engine) = route.strip_prefix("/engines/") {
                    result["protocol"] == "agent-v1" && result["engineId"] == engine
                } else {
                    result["protocol"] == "gateway-v1" && result["channel"] == &route[1..]
                };
                if !valid {
                    return Err("网关协议不匹配");
                }
                ws.send(Message::Text(json!({"method":"initialized"}).to_string()))
                    .await
                    .map_err(|_| "初始化失败")?;
                break;
            }
        }
        Err("请求失败")
    }
}

impl Client {
    pub(super) fn address(&self) -> String {
        self.base.to_string()
    }
    pub(super) async fn pair(address: &str, code: String, pem: &str) -> Result<(Self, Value)> {
        let mut client = Self::new(address, code, pem)?;
        let device = client.call("/pair", "device/pair", json!({})).await?;
        client.token = device["token"].as_str().ok_or("配对响应无效")?.to_owned();
        Ok((client, json!({"id":device["id"],"role":device["role"]})))
    }
    pub(super) async fn browse(
        &self,
        engine: Option<String>,
        thread: Option<String>,
    ) -> Result<Value> {
        let Some(id) = engine else {
            return self.call("/gateway", "engines/list", json!({})).await;
        };
        if id.is_empty()
            || id.len() > 64
            || !id.bytes().enumerate().all(|(i, c)| {
                c.is_ascii_lowercase() || c.is_ascii_digit() || (i > 0 && matches!(c, b'-' | b'_'))
            })
        {
            return Err("引擎 ID 无效");
        }
        let route = format!("/engines/{id}");
        match thread {
            None => {
                self.call(&route, "thread/list", json!({"limit":50,"archived":false}))
                    .await
            }
            Some(t) => {
                self.call(
                    &route,
                    "thread/turns/list",
                    json!({"threadId":t,"sortDirection":"desc","limit":20,"itemsView":"summary"}),
                )
                .await
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reject_invalid_input() {
        for addr in [
            "ws://localhost",
            "wss://host/path",
            "wss://host/?token=x",
            "wss://name@host",
        ] {
            assert!(Client::new(addr, "a".repeat(32), "").is_err());
        }
        assert!(Client::new("wss://host", "a".repeat(32), "PRIVATE KEY").is_err());
    }
    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway() {
        let var = |k| std::env::var(k).unwrap();
        let url = format!("wss://127.0.0.1:{}", var("TEST_PORT"));
        let code = var("TEST_PAIR");
        let wrong = Client::new(&url, code.clone(), "").unwrap();
        assert!(wrong
            .call("/pair", "device/pair", json!({}))
            .await
            .unwrap_err()
            .contains("TLS"));
        let (c, d) = Client::pair(
            &url,
            code,
            &std::fs::read_to_string(var("TEST_PEM")).unwrap(),
        )
        .await
        .unwrap();
        assert_eq!(d["role"], "viewer");
        assert!(d.get("token").is_none());
        assert!(c.browse(Some("../codex".into()), None).await.is_err());
        assert!(c.browse(Some("codex".into()), None).await.is_err());
        let list = c.browse(None, None).await.unwrap();
        assert!(list["engines"]
            .as_array()
            .unwrap()
            .iter()
            .any(|e| e["id"] == "agy"));
        let threads = c.browse(Some("agy".into()), None).await.unwrap();
        assert!(threads["data"]
            .as_array()
            .unwrap()
            .iter()
            .any(|t| t["id"] == "one"));
        let turns = c
            .browse(Some("agy".into()), Some("one".into()))
            .await
            .unwrap();
        assert!(turns["data"][0]["items"]
            .as_array()
            .unwrap()
            .iter()
            .any(|i| i["text"] == "answer"));
    }
}
