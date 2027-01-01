// Proxy authentication belongs to the outer connection only. The gateway
// token is sent after the end-to-end WSS handshake, never in CONNECT.
use super::*;
use base64::{
    engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
    Engine as _,
};
use project::clean;
use russh::{
    client as ssh,
    keys::{key::PrivateKeyWithHashAlg, HashAlg, PublicKeyOrCertificate},
};
use std::net::IpAddr;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub(super) trait Transport: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Transport for T {}
pub(super) type Stream = Box<dyn Transport>;
const INVALID: &str = "代理配置无效，请检查协议、主机、端口和认证方式";
const HEADERS: &str = "CONNECT 请求头无效，不能重复、覆盖协议字段或包含控制字符";
const SECRET: &str = "代理凭据无效或已更换认证目标，请重新填写";
const REJECT: &str = "代理认证失败，请核对用户名、密码或令牌";
const FAILURE: &str = "代理握手失败，请检查协议和端口";
const UNAVAILABLE: &str = "无法连接代理，请检查代理地址和网络";
const TIMEOUT_PROXY: &str = "代理连接超时，请检查网络和代理状态";
const REFUSED: &str = "代理拒绝连接到网关，请核对目标地址、端口和转发权限";
const SSH_PIN: &str = "SSH 主机指纹不符，连接已停止。请通过可信渠道核对主机密钥";
const PROXY_CERT: &str = "HTTPS 代理证书验证失败，请核对代理域名和证书";
pub(super) fn category(message: &str) -> Option<&'static str> {
    match message {
        REJECT | SECRET => Some("proxyAuth"),
        PROXY_CERT | SSH_PIN => Some("proxyTrust"),
        FAILURE | UNAVAILABLE | TIMEOUT_PROXY | REFUSED => Some("proxy"),
        _ => None,
    }
}
#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
enum Auth {
    None,
    Basic,
    Bearer,
    Password,
    Key,
}
#[derive(Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Draft {
    name: String,
    address: String,
    auth: Auth,
    #[serde(default)]
    username: String,
    secret: Option<String>,
    headers: Option<String>,
    private_key: Option<String>,
    #[serde(default)]
    fingerprint: String,
    #[serde(default)]
    local_dns: bool,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Proxy {
    pub(super) id: String,
    config: Draft,
}
fn endpoint(s: &str) -> Result<(Url, String, u16)> {
    let u = Url::parse(s).map_err(|_| INVALID)?;
    let host = u
        .host_str()
        .filter(|v| !v.is_empty())
        .ok_or(INVALID)?
        .trim_matches(['[', ']'])
        .to_string();
    let port = u.port().unwrap_or(match u.scheme() {
        "http" => 80,
        "https" => 443,
        "ssh" => 22,
        "socks5" => 1080,
        _ => return Err(INVALID),
    });
    if !clean(s)
        || s.contains(['@', '\\'])
        || s.len() > 1024
        || port == 0
        || !matches!(u.path(), "" | "/")
        || !u.username().is_empty()
        || u.password().is_some()
        || u.query().is_some()
        || u.fragment().is_some()
        || host.contains(['%', ' ', '/', '@'])
    {
        return Err(INVALID);
    }
    Ok((u, host, port))
}
fn headers(raw: &str) -> Result<String> {
    if raw.len() > 8192 {
        return Err(HEADERS);
    }
    let mut names = std::collections::HashSet::new();
    let mut out = String::new();
    for line in raw.lines() {
        let (k, v) = line.split_once(':').ok_or(HEADERS)?;
        let key = k.trim();
        let name = key.to_ascii_lowercase();
        if key.is_empty()
            || !clean(line)
            || !line.is_ascii()
            || !key.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
            || matches!(
                name.as_str(),
                "host"
                    | "connection"
                    | "proxy-connection"
                    | "authorization"
                    | "proxy-authorization"
                    | "content-length"
                    | "transfer-encoding"
                    | "upgrade"
                    | "trailer"
                    | "te"
                    | "expect"
                    | "keep-alive"
            )
            || !names.insert(name)
            || names.len() > 32
        {
            return Err(HEADERS);
        }
        out.push_str(&format!("{key}: {}\r\n", v.trim()));
    }
    Ok(out)
}
impl Proxy {
    pub(super) fn prepare(id: String, mut d: Draft, previous: Option<&Self>) -> Result<Self> {
        uuid::Uuid::parse_str(&id).map_err(|_| INVALID)?;
        d.name = d.name.trim().into();
        d.username = d.username.trim().into();
        d.fingerprint = d.fingerprint.trim().into();
        let (u, _, _) = endpoint(d.address.trim())?;
        d.address = u.to_string();
        let http = matches!(u.scheme(), "http" | "https");
        let socks = u.scheme() == "socks5";
        let ssh = u.scheme() == "ssh";
        if d.name.is_empty()
            || d.name.len() > 160
            || !clean(&d.name)
            || !clean(&d.username)
            || d.username.len() > 255
            || !matches!(
                (&d.auth, u.scheme()),
                (Auth::None | Auth::Basic | Auth::Bearer, "http" | "https")
                    | (Auth::None | Auth::Password, "socks5")
                    | (Auth::Password | Auth::Key, "ssh")
            )
        {
            return Err(INVALID);
        }
        if matches!(d.auth, Auth::Password | Auth::Basic | Auth::Key) {
            if d.username.is_empty() || (d.auth == Auth::Basic && d.username.contains(':')) {
                return Err(INVALID);
            }
        } else {
            d.username.clear();
        }
        if ssh {
            if d.fingerprint
                .strip_prefix("SHA256:")
                .and_then(|v| STANDARD_NO_PAD.decode(v).ok())
                .is_none_or(|v| v.len() != 32)
            {
                return Err("请输入可信的 SSH 主机 SHA256 指纹");
            }
        } else {
            d.fingerprint.clear();
        }
        d.local_dns &= socks;
        let previous = previous.map(|p| &p.config);
        let same = previous.filter(|p| {
            p.address == d.address
                && p.auth == d.auth
                && p.username == d.username
                && p.fingerprint == d.fingerprint
        });
        if http {
            if d.headers.is_none() {
                if previous.is_some_and(|p| p.headers.is_some()) && same.is_none() {
                    return Err("代理目标已更改，请重新填写或清除自定义请求头");
                }
                d.headers = same.and_then(|p| p.headers.clone());
            }
            d.headers = d.headers.filter(|s| !s.is_empty());
            if let Some(h) = &d.headers {
                headers(h)?;
            }
        } else {
            d.headers = None;
        }
        if d.auth == Auth::None {
            d.secret = None;
        } else if d.secret.is_none() && d.private_key.is_none() {
            d.secret = same.and_then(|p| p.secret.clone());
        }
        if d.auth == Auth::Key {
            if d.private_key.is_none() {
                d.private_key = same.and_then(|p| p.private_key.clone());
            }
            if d.private_key
                .as_ref()
                .is_none_or(|k| k.is_empty() || k.len() > 1024 * 1024)
            {
                return Err("请重新选择 SSH 私钥文件（最大 1 MiB）");
            }
        } else {
            d.private_key = None;
        }
        d.secret = d.secret.filter(|s| !s.is_empty());
        if d.secret.as_ref().is_some_and(|s| {
            !clean(s)
                || s.len() > 8192
                || (socks && s.len() > 255)
                || (d.auth == Auth::Bearer && !s.bytes().all(|b| b.is_ascii_graphic()))
        }) || (d.secret.is_none() && !matches!(d.auth, Auth::None | Auth::Key))
        {
            return Err(SECRET);
        }
        Ok(Self { id, config: d })
    }
    #[cfg(any(target_os = "android", test))]
    pub(super) fn restore(v: Value) -> Result<Self> {
        let p: Self = serde_json::from_value(v).map_err(|_| INVALID)?;
        Self::prepare(p.id, p.config, None)
    }
    pub(super) fn summary(&self) -> Value {
        let c = &self.config;
        json!({
            "id": self.id, "name": c.name, "address": c.address, "auth": c.auth,
            "username": c.username, "fingerprint": c.fingerprint, "localDns": c.local_dns,
            "hasHeaders": c.headers.is_some(), "hasSecret": c.secret.is_some(),
            "hasKey": c.private_key.is_some()
        })
    }
    pub(super) async fn tunnel(&self, host: &str, port: u16) -> Result<Stream> {
        timeout(Duration::from_secs(12), self.establish(host, port))
            .await
            .map_err(|_| TIMEOUT_PROXY)?
    }
    async fn establish(&self, host: &str, port: u16) -> Result<Stream> {
        let d = &self.config;
        let (u, server, proxy_port) = endpoint(&d.address)?;
        let mut tcp = TcpStream::connect((server.as_str(), proxy_port))
            .await
            .map_err(|_| UNAVAILABLE)?;
        let _ = tcp.set_nodelay(true);
        match u.scheme() {
            "ssh" => ssh_tunnel(tcp, d, host, port).await,
            "socks5" => {
                socks(&mut tcp, d, host, port).await?;
                Ok(Box::new(tcp))
            }
            _ => {
                let mut socket: Stream = if u.scheme() == "https" {
                    let tls = TlsConnector::from(super::tls_config("")?)
                        .connect(ServerName::try_from(server).map_err(|_| INVALID)?, tcp)
                        .await
                        .map_err(|_| PROXY_CERT)?;
                    Box::new(tls)
                } else {
                    Box::new(tcp)
                };
                connect(&mut socket, d, host, port).await?;
                Ok(socket)
            }
        }
    }
}
async fn connect<S: AsyncRead + AsyncWrite + Unpin>(
    s: &mut S,
    d: &Draft,
    host: &str,
    port: u16,
) -> Result<()> {
    let target = if host.contains(':') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    let mut request =
        format!("CONNECT {target} HTTP/1.1\r\nHost: {target}\r\nProxy-Connection: Keep-Alive\r\n");
    request.push_str(&headers(d.headers.as_deref().unwrap_or(""))?);
    if let Some(secret) = &d.secret {
        let auth = match d.auth {
            Auth::Basic => format!(
                "Basic {}",
                STANDARD.encode(format!("{}:{secret}", d.username))
            ),
            Auth::Bearer => format!("Bearer {secret}"),
            _ => return Err(INVALID),
        };
        request.push_str(&format!("Proxy-Authorization: {auth}\r\n"));
    }
    request.push_str("\r\n");
    s.write_all(request.as_bytes()).await.map_err(|_| FAILURE)?;
    s.flush().await.map_err(|_| FAILURE)?;
    let mut buf = Vec::new();
    while !buf.ends_with(b"\r\n\r\n") {
        if buf.len() >= 32768 {
            return Err(FAILURE);
        }
        buf.push(s.read_u8().await.map_err(|_| FAILURE)?);
    }
    let mut status = std::str::from_utf8(buf.split(|b| *b == b'\r').next().ok_or(FAILURE)?)
        .map_err(|_| FAILURE)?
        .split_ascii_whitespace();
    if !matches!(status.next(), Some("HTTP/1.1" | "HTTP/1.0")) {
        return Err(FAILURE);
    }
    match status.next().and_then(|v| v.parse::<u16>().ok()) {
        Some(200..=299) => Ok(()),
        Some(407 | 401) => Err(REJECT),
        Some(_) => Err(REFUSED),
        _ => Err(FAILURE),
    }
}
async fn socks<S: AsyncRead + AsyncWrite + Unpin>(
    s: &mut S,
    d: &Draft,
    host: &str,
    port: u16,
) -> Result<()> {
    let method = if d.auth == Auth::Password { 2 } else { 0 };
    let mut reply = [0u8; 2];
    s.write_all(&[5, 1, method]).await.map_err(|_| FAILURE)?;
    s.read_exact(&mut reply).await.map_err(|_| FAILURE)?;
    if reply != [5, method] {
        return Err(REJECT);
    }
    if method == 2 {
        let secret = d.secret.as_deref().ok_or(SECRET)?;
        let mut buf = vec![1, d.username.len() as u8];
        buf.extend(d.username.as_bytes());
        buf.push(secret.len() as u8);
        buf.extend(secret.as_bytes());
        s.write_all(&buf).await.map_err(|_| FAILURE)?;
        s.read_exact(&mut reply).await.map_err(|_| FAILURE)?;
        if reply != [1, 0] {
            return Err(REJECT);
        }
    }
    let ip = match host.parse::<IpAddr>() {
        Ok(ip) => Some(ip),
        Err(_) if d.local_dns => Some(
            tokio::net::lookup_host((host, port))
                .await
                .map_err(|_| UNREACHABLE)?
                .next()
                .ok_or(UNREACHABLE)?
                .ip(),
        ),
        _ => None,
    };
    let mut bytes = vec![5, 1, 0];
    match ip {
        Some(IpAddr::V4(ip)) => {
            bytes.push(1);
            bytes.extend(ip.octets());
        }
        Some(IpAddr::V6(ip)) => {
            bytes.push(4);
            bytes.extend(ip.octets());
        }
        None => {
            bytes.push(3);
            bytes.push(host.len().try_into().map_err(|_| INVALID)?);
            bytes.extend(host.as_bytes());
        }
    }
    bytes.extend(port.to_be_bytes());
    s.write_all(&bytes).await.map_err(|_| FAILURE)?;
    let mut head = [0; 4];
    s.read_exact(&mut head).await.map_err(|_| FAILURE)?;
    if head[0] != 5 || head[2] != 0 {
        return Err(FAILURE);
    }
    if head[1] != 0 {
        return Err(REFUSED);
    }
    let len = match head[3] {
        1 => 4,
        4 => 16,
        3 => s.read_u8().await.map_err(|_| FAILURE)? as usize,
        _ => return Err(FAILURE),
    };
    s.read_exact(&mut vec![0; len + 2])
        .await
        .map_err(|_| FAILURE)?;
    Ok(())
}
struct Pinned(String);
impl ssh::Handler for Pinned {
    type Error = russh::Error;
    async fn check_server_key(
        &mut self,
        key: &PublicKeyOrCertificate,
    ) -> std::result::Result<bool, Self::Error> {
        Ok(key.public_key().fingerprint(HashAlg::Sha256).to_string() == self.0)
    }
}
async fn ssh_tunnel(
    tcp: impl Transport + 'static,
    d: &Draft,
    host: &str,
    port: u16,
) -> Result<Stream> {
    let mut config = ssh::Config::default();
    config.keepalive_interval = Some(Duration::from_secs(30));
    config.keepalive_max = 3;
    let mut session = ssh::connect_stream(Arc::new(config), tcp, Pinned(d.fingerprint.clone()))
        .await
        .map_err(|e| match e {
            russh::Error::UnknownKey | russh::Error::WrongServerSig => SSH_PIN,
            _ => FAILURE,
        })?;
    let result = if let Some(key) = &d.private_key {
        let key = key.clone();
        let phrase = d.secret.clone();
        let key = tokio::task::spawn_blocking(move || {
            russh::keys::decode_secret_key(&key, phrase.as_deref())
        })
        .await
        .map_err(|_| SECRET)?
        .map_err(|_| SECRET)?;
        let hash = session
            .best_supported_rsa_hash()
            .await
            .map_err(|_| FAILURE)?
            .flatten();
        session
            .authenticate_publickey(
                d.username.clone(),
                PrivateKeyWithHashAlg::new(Arc::new(key), hash),
            )
            .await
    } else {
        session
            .authenticate_password(d.username.clone(), d.secret.clone().ok_or(SECRET)?)
            .await
    }
    .map_err(|_| REJECT)?;
    if !result.success() {
        return Err(REJECT);
    }
    let channel = session
        .channel_open_direct_tcpip(host.to_string(), port as u32, "127.0.0.1", 0)
        .await
        .map_err(|_| REFUSED)?;
    Ok(Box::new(channel.into_stream()))
}

#[cfg(test)]
pub(super) mod tests;
