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
    tungstenite::{client::IntoClientRequest, error::ProtocolError, Error as WsError, Message},
};
use url::Url;

pub(super) type Result<T> = std::result::Result<T, &'static str>;
const REVOKED: &str = "设备授权已失效，请在管理中断开并重新配对";
const DENIED: &str = "无法访问该引擎，请检查设备权限";
const INTERRUPTED: &str = "连接中断";
const TCP_TIMEOUT: &str = "连接网关端口超时，请检查地址和网络";
const TLS_INVALID: &str = "TLS 验证失败，请核对域名和证书";
const TLS_INTERRUPTED: &str = "TLS 握手中断，请检查网络后重试";
const WS_INTERRUPTED: &str = "WebSocket 握手中断，请检查网络后重试";
const INIT_INTERRUPTED: &str = "网关初始化中断，请重试";
const HANDSHAKE_TIMEOUT: &str = "网关握手超时，请检查网络后重试";
const CLAIM_UNKNOWN: &str = "未确认配对结果，配对码可能已使用。请在 Mac 核对设备，必要时申请新码";
const UNREACHABLE: &str = "无法连接网关，请检查地址和网络";
const TIMEOUT: &str = "网关响应超时，请刷新重试";
const OVERLOADED: &str = "网关繁忙，请稍后再试";

fn transient(message: &str) -> bool {
    matches!(
        message,
        UNREACHABLE
            | TCP_TIMEOUT
            | TLS_INTERRUPTED
            | WS_INTERRUPTED
            | INIT_INTERRUPTED
            | HANDSHAKE_TIMEOUT
            | TIMEOUT
            | INTERRUPTED
            | OVERLOADED
    )
}

pub(super) fn read_failure(message: &str) -> Value {
    let kind = match message {
        REVOKED => "revoked",
        DENIED => "denied",
        _ if transient(message) => "transient",
        _ => proxy::category(message).unwrap_or("other"),
    };
    json!({"kind":kind,"message":message})
}

use serde::{Deserialize, Serialize};
pub(crate) mod account;
pub(crate) mod agy;
pub(crate) mod codex;
pub(crate) mod diagnostics;
pub(crate) mod directory;
#[cfg(any(target_os = "android", test))]
pub(crate) mod download;
pub(crate) mod models;
pub(crate) mod plugins;
pub(crate) mod profiles;
pub(crate) mod project;
pub(crate) mod proxy;
mod reads;
pub(crate) use reads::timeline_page;
mod runtime;
pub(crate) mod search;
pub(crate) mod tasks;

#[derive(Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Engine {
    #[default]
    Codex,
    Agy,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Operation {
    #[serde(default)]
    pub engine: Engine,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub revision: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub selection: Option<models::Selection>,
    pub thread: String,
    #[serde(default, skip_serializing_if = "is_zero")]
    pub attachment_count: usize,
    pub text: String,
    pub client_id: String,
    pub turn_id: Option<String>,
}

fn is_zero(n: &usize) -> bool {
    *n == 0
}

impl Operation {
    pub(crate) fn valid_text(text: &str) -> bool {
        !text.trim().is_empty() && text.len() <= 64 * 1024
    }
    pub fn new(engine: Engine, thread: String, text: String) -> Result<Self> {
        Self::compose(engine, thread, text, 0)
    }
    pub fn compose(
        engine: Engine,
        thread: String,
        text: String,
        attachment_count: usize,
    ) -> Result<Self> {
        let media_only = attachment_count > 0 && engine == Engine::Codex && text.is_empty();
        if (!media_only && !Self::valid_text(&text)) || thread.is_empty() || thread.len() > 128 {
            return Err("请填写有效的会话和文本，最多 64 KiB");
        }
        if engine == Engine::Agy
            && (text.len() > 8192 || text.trim() != text || text.contains('\0'))
        {
            return Err("AGY 仅支持 8192 字节以内的纯文本");
        }
        Ok(Self {
            engine,
            attachment_count,
            revision: None,
            selection: None,
            thread,
            text,
            client_id: uuid::Uuid::new_v4().to_string(),
            turn_id: None,
        })
    }
}

type Socket = tokio_tungstenite::WebSocketStream<tokio_rustls::client::TlsStream<proxy::Stream>>;

#[derive(Clone)]
pub(super) struct Client {
    pub(crate) pending: Option<Operation>,
    #[cfg(any(target_os = "android", test))]
    pub(crate) pem: String,
    reads: Arc<reads::Reads>,
    base: Url,
    token: String,
    tls: Arc<ClientConfig>,
    pub(super) proxy: Option<Arc<proxy::Proxy>>,
    device: Value,
    pub(super) saved: bool,
}

fn tls_config(pem: &str) -> Result<Arc<ClientConfig>> {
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
    Ok(Arc::new(tls))
}
fn hex(value: &str, length: usize) -> bool {
    value.len() == length && value.bytes().all(|b| b.is_ascii_hexdigit())
}

impl Client {
    fn new(address: &str, code: String, pem: &str) -> Result<Self> {
        if !hex(&code, 32) {
            return Err("请输入 32 位配对码");
        }
        Self::with_credential(address, code, pem, Value::Null)
    }

    fn with_credential(address: &str, token: String, pem: &str, device: Value) -> Result<Self> {
        let base = Url::parse(address).map_err(|_| "地址无效")?;
        if base.scheme() != "wss"
            || base.host().is_none()
            || base.port() == Some(0)
            || !base.username().is_empty()
            || base.password().is_some()
            || base.path() != "/"
            || base.query().is_some()
            || base.fragment().is_some()
        {
            return Err("请填写 WSS 根地址");
        }
        let tls = tls_config(pem)?;
        Ok(Self {
            pending: None,
            #[cfg(any(target_os = "android", test))]
            pem: pem.to_owned(),
            base,
            token,
            device,
            tls,
            reads: Arc::default(),
            proxy: None,
            saved: false,
        })
    }

    async fn call(&self, route: &str, method: &str, params: Value) -> Result<Value> {
        timeout(Duration::from_secs(20), self.request(route, method, params))
            .await
            .map_err(|_| TIMEOUT)?
    }
    async fn request(&self, route: &str, method: &str, params: Value) -> Result<Value> {
        let mut ws = self.open(route).await?;
        let result = rpc(&mut ws, 2, method, params).await;
        let _ = ws.close(None).await;
        result
    }
    async fn open(&self, route: &str) -> Result<Socket> {
        self.open_with_capabilities(route, false).await
    }
    async fn secure(&self, url: &Url) -> Result<tokio_rustls::client::TlsStream<proxy::Stream>> {
        let host = url
            .host_str()
            .ok_or("缺少主机")?
            .trim_matches(['[', ']'])
            .to_owned();
        let port = url.port_or_known_default().unwrap_or(443);
        let tcp: proxy::Stream = if let Some(proxy) = &self.proxy {
            proxy.tunnel(&host, port).await?
        } else {
            let tcp = timeout(
                Duration::from_secs(6),
                TcpStream::connect((host.as_str(), port)),
            )
            .await
            .map_err(|_| TCP_TIMEOUT)?
            .map_err(|_| UNREACHABLE)?;
            // Initialization and the request are small consecutive frames.
            let _ = tcp.set_nodelay(true);
            Box::new(tcp)
        };
        TlsConnector::from(self.tls.clone())
            .connect(ServerName::try_from(host).map_err(|_| "主机名无效")?, tcp)
            .await
            .map_err(|e| match e.kind() {
                std::io::ErrorKind::UnexpectedEof
                | std::io::ErrorKind::ConnectionReset
                | std::io::ErrorKind::TimedOut
                | std::io::ErrorKind::BrokenPipe
                | std::io::ErrorKind::ConnectionAborted => TLS_INTERRUPTED,
                _ => TLS_INVALID,
            })
    }
    async fn open_with_capabilities(&self, route: &str, interactive: bool) -> Result<Socket> {
        let mut url = self.base.clone();
        url.set_path(route);
        let tls = self.secure(&url).await?;
        let mut request = url.as_str().into_client_request().map_err(|_| "地址无效")?;
        request.headers_mut().insert(
            "authorization",
            format!("Bearer {}", self.token)
                .parse()
                .map_err(|_| "凭据格式错误")?,
        );
        let (mut ws, _) = client_async(request, tls).await.map_err(|err| match err {
            WsError::Http(response) if response.status() == 401 => match route {
                "/pair" => "配对码无效、已使用或已过期",
                "/gateway" => REVOKED,
                _ => DENIED,
            },
            WsError::Http(response) if response.status() == 503 => OVERLOADED,
            WsError::Io(_)
            | WsError::ConnectionClosed
            | WsError::Protocol(
                ProtocolError::HandshakeIncomplete | ProtocolError::ResetWithoutClosingHandshake,
            ) => WS_INTERRUPTED,
            _ => "网关握手失败，请检查网络和服务状态",
        })?;
        let mut capabilities = json!({"experimentalApi":true});
        if interactive {
            capabilities["requiredHumanApproval"] = json!(true)
        }
        let info = rpc(
            &mut ws,
            1,
            "initialize",
            json!({
                "clientInfo":{"name":"tapmyagent_preview","version":env!("CARGO_PKG_VERSION")},
                "capabilities":capabilities
            }),
        )
        .await
        .map_err(|e| {
            if e == INTERRUPTED {
                INIT_INTERRUPTED
            } else {
                e
            }
        })?;
        let valid = if let Some(engine) = route.strip_prefix("/engines/") {
            info["protocol"] == "agent-v1" && info["engineId"] == engine
        } else {
            info["protocol"] == "gateway-v1" && info["channel"] == route[1..]
        };
        if !valid {
            return Err("网关协议不匹配");
        }
        ws.send(Message::Text(json!({"method":"initialized"}).to_string()))
            .await
            .map_err(|_| INIT_INTERRUPTED)?;
        Ok(ws)
    }
}

async fn next_json(ws: &mut Socket) -> Result<Value> {
    loop {
        match ws.next().await {
            Some(Ok(Message::Text(raw))) => {
                return serde_json::from_str(&raw).map_err(|_| "响应无效")
            }
            Some(Ok(Message::Close(Some(reason)))) if reason.reason == "revoked" => {
                return Err(REVOKED)
            }
            Some(Ok(Message::Ping(_))) => ws.flush().await.map_err(|_| INTERRUPTED)?,
            Some(Ok(Message::Pong(_))) => return Ok(Value::Null),
            _ => return Err(INTERRUPTED),
        }
    }
}

pub(crate) const REJECTED: &str = "请求被拒绝，请检查引擎状态和权限";
async fn rpc(ws: &mut Socket, id: u32, method: &str, params: Value) -> Result<Value> {
    rpc_with_events(ws, id, method, params, |_| {}).await
}
async fn rpc_with_events(
    ws: &mut Socket,
    id: u32,
    method: &str,
    params: Value,
    mut notify: impl FnMut(Value),
) -> Result<Value> {
    ws.send(Message::Text(
        json!({"id":id,"method":method,"params":params}).to_string(),
    ))
    .await
    .map_err(|_| INTERRUPTED)?;
    loop {
        let mut reply = next_json(ws).await?;
        if reply["id"] == id && reply.get("method").is_none() {
            if !reply["error"].is_null() {
                return Err(REJECTED);
            }
            return reply.get_mut("result").map(Value::take).ok_or("响应无效");
        }
        notify(reply);
    }
}

fn identity(device: &Value) -> Result<Value> {
    if !device["id"].as_str().is_some_and(|id| hex(id, 16))
        || !matches!(device["role"].as_str(), Some("operator" | "viewer"))
    {
        return Err("设备信息无效");
    }
    Ok(json!({"id":device["id"],"role":device["role"]}))
}

impl Client {
    pub(super) fn info(&self) -> Value {
        json!({"address":self.base.as_str(),"id":self.device["id"],"role":self.device["role"],"saved":self.saved,"pending":self.pending})
    }
    #[cfg(any(target_os = "android", test))]
    pub(super) fn credentials(&self, pem: &str) -> Value {
        json!({"address":self.base.as_str(),"device": self.device,"pem":pem,"token":self.token,"pending":self.pending})
    }
    #[cfg(any(target_os = "android", test))]
    pub(super) fn restore(v: Value) -> Result<Self> {
        let err = "保存的配对信息无效，请重新配对";
        let token = v["token"].as_str().filter(|s| hex(s, 64)).ok_or(err)?;
        let mut client = Self::with_credential(
            v["address"].as_str().ok_or(err)?,
            token.into(),
            v["pem"].as_str().ok_or(err)?,
            identity(&v["device"])?,
        )?;
        client.pending = serde_json::from_value(v["pending"].clone()).map_err(|_| err)?;
        client.saved = true;
        Ok(client)
    }
    #[cfg(test)]
    pub(super) async fn pair(
        address: &str,
        code: String,
        pem: &str,
        progress: impl Fn(String),
    ) -> Result<Self> {
        Self::pair_via(address, code, pem, None, progress).await
    }
    pub(super) async fn pair_via(
        address: &str,
        code: String,
        pem: &str,
        proxy: Option<Arc<proxy::Proxy>>,
        progress: impl Fn(String),
    ) -> Result<Self> {
        let mut client = Client::new(address, code, pem)?;
        client.set_proxy(proxy);
        // The gateway checks authorization at upgrade, but only device/pair
        // consumes the code. Never retry that RPC, even on a lost response.
        const DELAYS: [u64; 2] = [1, 3];
        let mut delays = DELAYS.into_iter().enumerate();
        let mut ws = loop {
            let result = timeout(Duration::from_secs(20), client.open("/pair"))
                .await
                .unwrap_or(Err(HANDSHAKE_TIMEOUT));
            match result {
                Ok(ws) => break ws,
                Err(e) if transient(e) => {
                    let Some((index, delay)) = delays.next() else {
                        return Err(e);
                    };
                    progress(format!(
                        "{e}。{delay} 秒后自动重连（{}/{}）",
                        index + 1,
                        DELAYS.len()
                    ));
                    tokio::time::sleep(Duration::from_secs(delay)).await;
                    progress("正在重新连接网关…".into());
                }
                Err(e) => return Err(e),
            }
        };
        progress("正在确认配对…".into());
        let device = timeout(
            Duration::from_secs(20),
            rpc(&mut ws, 2, "device/pair", json!({})),
        )
        .await
        .map_err(|_| CLAIM_UNKNOWN)?
        .map_err(|e| if e == REJECTED { e } else { CLAIM_UNKNOWN })?;
        // Closing a slow socket must not discard a successful claim.
        let _ = timeout(Duration::from_millis(250), ws.close(None)).await;
        client.token = device["token"]
            .as_str()
            .filter(|s| hex(s, 64))
            .ok_or("配对响应无效")?
            .to_owned();
        client.device = identity(&device)?;
        Ok(client)
    }
    #[cfg(test)]
    pub(super) async fn browse(
        &self,
        engine: Option<String>,
        thread: Option<String>,
    ) -> Result<Value> {
        self.page(engine, thread, None).await
    }
    pub(super) async fn page(
        &self,
        engine: Option<String>,
        thread: Option<String>,
        cursor: Option<String>,
    ) -> Result<Value> {
        let Some(id) = engine else {
            return self.browse_rpc("/gateway", "engines/list", json!({})).await;
        };
        if id.is_empty()
            || id.len() > 64
            || !id.bytes().enumerate().all(|(i, c)| {
                c.is_ascii_lowercase() || c.is_ascii_digit() || (i > 0 && matches!(c, b'-' | b'_'))
            })
        {
            return Err("引擎 ID 无效");
        }
        if id == "agy" && cursor.is_none() && self.device["role"] == "operator" {
            if let Some(t) = &thread {
                return self.agy_page(t).await;
            }
        }
        let route = format!("/engines/{id}");
        let (method, mut params) = match thread {
            None => ("thread/list", json!({"limit":50,"archived":false})),
            Some(t) => (
                "thread/turns/list",
                json!({"threadId":t,"sortDirection":"desc","limit":20,"itemsView":"summary"}),
            ),
        };
        if let Some(cursor) = cursor {
            params["cursor"] = Value::String(cursor);
        }
        let page = self.browse_rpc(&route, method, params).await;
        // An engine 401 can mean a missing engine or a revoked device.
        if matches!(page, Err(DENIED)) {
            self.call("/gateway", "engines/list", json!({})).await?;
        }
        page
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_retry_transport_failures() {
        for message in [
            INTERRUPTED,
            TIMEOUT,
            UNREACHABLE,
            OVERLOADED,
            TCP_TIMEOUT,
            TLS_INTERRUPTED,
            WS_INTERRUPTED,
            INIT_INTERRUPTED,
            HANDSHAKE_TIMEOUT,
        ] {
            assert_eq!(read_failure(message)["kind"], "transient");
        }
        for message in [
            REVOKED,
            DENIED,
            CLAIM_UNKNOWN,
            REJECTED,
            "TLS 验证失败",
            "响应无效",
        ] {
            assert_ne!(read_failure(message)["kind"], "transient");
        }
    }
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
    #[test]
    fn restore_pending_before_and_after_ack() {
        let v = json!({"address":"wss://host","token":"a".repeat(64),"pem":"","device":{"id":"b".repeat(16),"role":"operator"}});
        let mut client = Client::restore(v).unwrap();
        assert!(client.pending.is_none());
        let mut op = Operation::new(Engine::Codex, "target".into(), "pending text".into()).unwrap();
        for turn in [None, Some("received".to_string())] {
            op.turn_id = turn;
            client.pending = Some(op.clone());
            let restored = Client::restore(client.credentials("")).unwrap();
            let info = restored.info();
            assert_eq!(info["pending"]["clientId"], op.client_id);
            assert_eq!(info["pending"]["turnId"], json!(op.turn_id));
            assert_eq!(info["pending"]["thread"], "target");
            assert_eq!(info["pending"]["text"], "pending text");
            assert!(info.get("token").is_none());
        }
    }
    #[test]
    fn restore_validates_credentials_and_keeps_token_private() {
        let mut v = json!({"address":"wss://host","token":"a".repeat(64),"pem":"","device":{"id":"b".repeat(16),"role":"operator"}});
        let client = Client::restore(v.clone()).unwrap();
        assert_eq!(client.credentials("")["token"], v["token"]);
        assert!(client.info().get("token").is_none());
        v["token"] = json!("a".repeat(32));
        assert!(Client::restore(v).is_err());
    }
    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway() {
        let var = |k| std::env::var(k).unwrap();
        let url = format!("wss://127.0.0.1:{}", var("TEST_PORT"));
        let code = var("TEST_PAIR");
        let pem = std::fs::read_to_string(var("TEST_PEM")).unwrap();
        assert!(matches!(
            Client::pair(&url, code.clone(), "", |_| panic!("never retry invalid trust")).await,
            Err(e) if e.contains("TLS")
        ));

        let faulty = format!("wss://127.0.0.1:{}", var("TEST_FAULT_PORT"));
        assert!(matches!(
            Client::pair(&faulty, "a".repeat(32), &pem, |_| {}).await,
            Err(CLAIM_UNKNOWN)
        ));

        // Pause the first TLS flight past the legacy five-second deadline.
        // Do not allow a successful retry to hide a server timeout.
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let slow = format!("wss://{}", listener.local_addr().unwrap());
        let port = var("TEST_PORT").parse::<u16>().unwrap();
        let relay = tokio::spawn(async move {
            let (mut inbound, _) = listener.accept().await.unwrap();
            let mut upstream = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
            tokio::time::sleep(Duration::from_secs(6)).await;
            let _ = tokio::io::copy_bidirectional(&mut inbound, &mut upstream).await;
        });
        let preflight = Client::new(&slow, code.clone(), &pem).unwrap();
        let mut ws = timeout(Duration::from_secs(15), preflight.open("/pair"))
            .await
            .unwrap()
            .unwrap();
        let _ = ws.close(None).await;
        relay.abort();

        let c = Client::pair(&url, code.clone(), &pem, |_| {})
            .await
            .unwrap();
        assert!(matches!(
            Client::pair(&url, code, &pem, |_| panic!("never retry a used pairing code")).await,
            Err(e) if e.contains("配对码")
        ));
        let d = c.info();
        let c = Client::restore(c.credentials(&std::fs::read_to_string(var("TEST_PEM")).unwrap()))
            .unwrap();
        assert_eq!(c.info()["id"], d["id"]);
        assert_eq!(d["role"], "viewer");
        assert!(d.get("token").is_none());
        assert!(c.browse(Some("../codex".into()), None).await.is_err());
        assert!(c.browse(Some("codex".into()), None).await.is_err());
        proxy::tests::exercise(&c, port).await;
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
        let history = || c.browse(Some("agy".into()), Some("one".into()));
        let route = "/engines/agy";
        assert_eq!(c.reads.next_id(route), 3);
        let first = history().await.unwrap();
        assert_eq!(c.reads.next_id(route), 4);
        c.reads.disconnect(route).await;
        assert_eq!(history().await.unwrap(), first);
        assert_eq!(c.reads.next_id(route), 3);
        // Exercise the real gateway's snapshot and public message search
        // with a read-only AGY device. No Codex route or account is needed.
        for archived in [false, true] {
            let directory = c
                .directory(directory::Directory {
                    engine: Engine::Agy,
                    archived,
                    zone_id: "UTC".into(),
                    day_starts: [400, 300, 200, 100],
                })
                .await
                .unwrap();
            let rows = directory["data"].as_array().unwrap();
            if archived {
                assert!(rows.is_empty());
            } else {
                assert_eq!(rows[0]["id"], "one");
                assert!(rows[0]["projectKey"].is_string());
                assert!(rows[0].get("turns").is_none());
            }
        }
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let events = tauri::ipc::Channel::new(move |body| {
            tx.send(body.deserialize::<Value>().unwrap()).unwrap();
            Ok(())
        });
        let query=serde_json::from_value(json!({"key":"read","engines":["agy"],"query":"answer","text":true,"running":false,"archived":false})).unwrap();
        c.search_engine(Engine::Agy, &query, &events).await.unwrap();
        let batch = rx.try_recv().unwrap();
        assert_eq!(batch["hits"][0]["id"], "one");
        assert!(batch["hits"][0]["turnId"].is_string());
        assert!(batch["hits"][0]["snippet"]
            .as_str()
            .unwrap()
            .contains("answer"));
        // Same thread ID, different certificates, roles and histories.
        let other = format!("wss://127.0.0.1:{}", var("TEST_OTHER_PORT"));
        let code = var("TEST_OTHER_PAIR");
        let other_pem = std::fs::read_to_string(var("TEST_OTHER_PEM")).unwrap();
        assert!(matches!(
            Client::pair(&other, code.clone(), &pem, |_| panic!("wrong gateway certificate")).await,
            Err(e) if e.contains("TLS")
        ));
        let second = Client::pair(&other, code, &other_pem, |_| {})
            .await
            .unwrap();
        let mut profiles = profiles::Profiles::default();
        profiles.add(c);
        let first = profiles.info().unwrap()["profile"]
            .as_str()
            .unwrap()
            .to_owned();
        profiles.add(second);
        assert!(profiles.client(&first).is_err());
        assert_eq!(profiles.info().unwrap()["role"], "operator");
        check_reply(profiles.current().unwrap(), "second reply").await;
        profiles.activate(&first).unwrap();
        assert_eq!(profiles.info().unwrap()["role"], "viewer");
        check_reply(&profiles.client(&first).unwrap(), "answer").await;
        profiles.remove_current();
        check_reply(profiles.current().unwrap(), "second reply").await;
    }

    async fn check_reply(c: &Client, reply: &str) {
        let turns = c
            .browse(Some("agy".into()), Some("one".into()))
            .await
            .unwrap();
        assert!(turns["data"][0]["items"]
            .as_array()
            .unwrap()
            .iter()
            .any(|i| i["text"] == reply));
    }
}

#[cfg(all(test, target_os = "macos"))]
mod live;
