use super::*;
use std::{net::TcpListener, process::Output, sync::Arc};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    net::TcpStream,
    time::{sleep, timeout},
};
use tokio_rustls::{
    TlsConnector,
    rustls::{
        ClientConfig, RootCertStore, ServerConfig,
        crypto::aws_lc_rs::default_provider,
        pki_types::{CertificateDer, PrivateKeyDer, ServerName, pem::PemObject},
    },
};

fn domain() -> String {
    format!("gui/{}", unsafe { libc::getuid() })
}
fn service() -> String {
    format!("{}/{LABEL}", domain())
}
// Unit tests must never bootstrap or stop the logged-in user's service.
#[cfg(test)]
fn ctl(args: &[&str]) -> Result<Output> {
    use std::os::unix::process::ExitStatusExt;
    let code = match args {
        ["print", name] if *name == domain() => 0,
        ["print", name] if *name == service() => 113,
        _ => bail!("launchctl mutation forbidden in tests"),
    };
    Ok(Output {
        status: std::process::ExitStatus::from_raw(code << 8),
        stdout: vec![],
        stderr: vec![],
    })
}
#[cfg(not(test))]
fn ctl(args: &[&str]) -> Result<Output> {
    Ok(Command::new("/bin/launchctl").args(args).output()?)
}
pub(super) fn active() -> Result<bool> {
    ensure!(
        ctl(&["print", &domain()])?.status.success(),
        "请使用 Mac 已登录桌面的用户运行"
    );
    let out = ctl(&["print", &service()])?;
    if out.status.success() {
        return Ok(true);
    }
    ensure!(
        out.status.code() == Some(113)
            || String::from_utf8_lossy(&out.stderr).contains("Could not find service"),
        "无法确认 launchd 服务状态"
    );
    Ok(false)
}

impl Config {
    pub(super) fn auto(&self) -> PathBuf {
        self.home
            .join("Library/LaunchAgents")
            .join(format!("{LABEL}.plist"))
    }
    pub(super) fn manual(&self) -> PathBuf {
        self.state.join(format!("{LABEL}.plist"))
    }
    pub(super) fn plist_bytes(&self) -> Result<Vec<u8>> {
        let value = json!({
            "Label":LABEL,"ProgramArguments":[self.bin,"serve"],"WorkingDirectory":self.app,
            "EnvironmentVariables":{"HOME":self.home,"LANG":"en_US.UTF-8","PATH":"/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
            "Umask":63,"RunAtLoad":true,"KeepAlive":{"SuccessfulExit":false},"ThrottleInterval":20,
            "StandardOutPath":"/dev/null","StandardErrorPath":self.state.join("gateway.log")
        });
        fn convert(v: &Value) -> Result<plist::Value> {
            Ok(match v {
                Value::String(s) => plist::Value::String(s.clone()),
                Value::Number(n) => plist::Value::Integer(n.as_i64().context("无效登录项")?.into()),
                Value::Bool(b) => plist::Value::Boolean(*b),
                Value::Array(a) => {
                    plist::Value::Array(a.iter().map(convert).collect::<Result<_>>()?)
                }
                Value::Object(o) => plist::Value::Dictionary(
                    o.iter()
                        .map(|(k, v)| Ok((k.clone(), convert(v)?)))
                        .collect::<Result<_>>()?,
                ),
                Value::Null => bail!("无效登录项"),
            })
        }
        let mut bytes = Vec::new();
        convert(&value)?.to_writer_xml(&mut bytes)?;
        Ok(bytes)
    }
    pub(super) fn owned(&self, path: &Path) -> Result<bool> {
        if !exists(path)? {
            return Ok(false);
        }
        private(path, false)?;
        ensure!(
            plist::Value::from_file(path)?
                == plist::Value::from_reader_xml(self.plist_bytes()?.as_slice())?,
            "已有其他登录项，未修改"
        );
        Ok(true)
    }
    pub(super) fn pin(&self) -> Result<Vec<u8>> {
        let path = self.app.join("mac-public.pem");
        let pem = if exists(&path)? {
            load(&path)?.context("证书丢失")?
        } else {
            PIN.to_vec()
        };
        ensure!(
            !String::from_utf8_lossy(&pem).contains("PRIVATE KEY"),
            "公钥证书格式无效"
        );
        Ok(pem)
    }
    pub(super) fn check_certificate(&self) -> Result<()> {
        self.validate_certificate(&self.pin()?)
    }
    pub(super) fn validate_certificate(&self, pin: &[u8]) -> Result<()> {
        ensure!(
            !pin.is_empty() && !String::from_utf8_lossy(pin).contains("PRIVATE KEY"),
            "公钥证书格式无效"
        );
        let cert = self.tls.join("tls.pem");
        let key = self.tls.join("tls.key");
        private(&cert, false)?;
        private(&key, false)?;
        ensure!(fs::read(&cert)? == pin, "固定的公钥证书与网关证书不一致");
        let chain =
            CertificateDer::pem_slice_iter(pin).collect::<std::result::Result<Vec<_>, _>>()?;
        ServerConfig::builder_with_provider(Arc::new(default_provider()))
            .with_safe_default_protocol_versions()?
            .with_no_client_auth()
            .with_single_cert(chain, PrivateKeyDer::from_pem_file(key)?)?;
        Ok(())
    }
    pub(super) fn check(&self) -> Result<()> {
        ensure!(
            ctl(&["print", &domain()])?.status.success(),
            "请使用 Mac 已登录桌面的用户运行"
        );
        self.check_certificate()?;
        TcpListener::bind((self.host.as_str(), 0)).context("无法绑定网关地址")?;
        if exists(&self.state.join("gateway.log"))? {
            private(&self.state.join("gateway.log"), false)?
        }
        Ok(())
    }
    // The pinned self-signed certificate is also verified for host and expiry.
    pub(super) async fn probe(&self) -> Result<()> {
        let pem = self.pin()?;
        let leaf = CertificateDer::from_pem_slice(&pem)?;
        let mut roots = RootCertStore::empty();
        // Trust only the pinned chain for this local probe and still compare the exact leaf.
        let anchor = CertificateDer::pem_slice_iter(&pem)
            .last()
            .context("缺少证书")??;
        roots.add(anchor)?;
        let config = ClientConfig::builder_with_provider(Arc::new(default_provider()))
            .with_safe_default_protocol_versions()?
            .with_root_certificates(roots)
            .with_no_client_auth();
        let stream = TcpStream::connect((self.host.as_str(), self.port)).await?;
        let mut socket = TlsConnector::from(Arc::new(config))
            .connect(ServerName::try_from(self.host.clone())?, stream)
            .await?;
        ensure!(
            socket
                .get_ref()
                .1
                .peer_certificates()
                .and_then(|c| c.first())
                == Some(&leaf),
            "证书不匹配"
        );
        let request = format!(
            "GET /gateway HTTP/1.1\r\nHost: {}:{}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {}\r\nSec-WebSocket-Version: 13\r\n\r\n",
            self.host,
            self.port,
            tokio_tungstenite::tungstenite::handshake::client::generate_key()
        );
        socket.write_all(request.as_bytes()).await?;
        let mut line = String::new();
        BufReader::new(socket).read_line(&mut line).await?;
        ensure!(line.starts_with("HTTP/1.1 401 "), "匿名拒绝检查未通过");
        Ok(())
    }
    pub(super) async fn require_ready(&self) -> Result<()> {
        ensure!(active()?, "网关未启动");
        timeout(Duration::from_secs(2), self.probe())
            .await
            .context("连接网关超时")??;
        Ok(())
    }
    pub(super) fn require_stopped(&self) -> Result<()> {
        ensure!(!active()?, "请先停止网关");
        Ok(())
    }
    pub(super) async fn status(&self) -> Result<()> {
        println!(
            "登录自启 {}",
            if self.owned(&self.auto())? {
                "已启用"
            } else {
                "未启用"
            }
        );
        if !active()? {
            println!("网关已停止");
            return Ok(());
        }
        println!(
            "AGY 桌面续聊 {}",
            if self.state.join("agy-enabled").exists() && self.state.join("agy-connected").exists()
            {
                "已连接"
            } else {
                "只读"
            }
        );
        println!(
            "AGY 原生 Hook {}",
            if self.state.join("agy-hooks-enabled").exists() {
                "已配置"
            } else {
                "未开启"
            }
        );
        self.require_ready().await?;
        println!(
            "网关已运行 · wss://{}:{} · 已验证 TLS 与匿名拒绝",
            self.host, self.port
        );
        Ok(())
    }
    pub(super) async fn start(&self, install: bool) -> Result<()> {
        self.check()?;
        let is_active = active()?;
        let auto = self.owned(&self.auto())?;
        let manual = self.owned(&self.manual())?;
        if is_active {
            ensure!(auto || manual, "已有其他进程占用服务名");
        } else {
            TcpListener::bind((self.host.as_str(), self.port)).context("网关端口被占用")?;
        }
        let dest = if install || auto {
            self.auto()
        } else {
            self.manual()
        };
        let parent = dest.parent().context("登录项路径无效")?;
        fs::create_dir_all(parent)?;
        ensure!(parent.symlink_metadata()?.is_dir(), "异常登录项目录");
        if !self.owned(&dest)? {
            create(&dest, &self.plist_bytes()?)?;
        }
        if !is_active {
            let status = ctl(&[
                "bootstrap",
                &domain(),
                dest.to_str().context("登录项路径无效")?,
            ])?;
            ensure!(
                status.status.success(),
                "启动失败 {}",
                String::from_utf8_lossy(&status.stderr).trim()
            );
        }
        for _ in 0..20 {
            if self.require_ready().await.is_ok() {
                break;
            }
            sleep(Duration::from_millis(400)).await;
        }
        self.require_ready().await?;
        self.status().await
    }
    pub(super) async fn stop(&self) -> Result<()> {
        if !active()? {
            return Ok(());
        }
        ensure!(
            self.owned(&self.auto())? || self.owned(&self.manual())?,
            "服务不属于本安装"
        );
        ensure!(
            ctl(&["bootout", &service()])?.status.success(),
            "无法停止服务"
        );
        for _ in 0..60 {
            if !active()? {
                return Ok(());
            }
            sleep(Duration::from_millis(250)).await;
        }
        bail!("服务仍在退出")
    }
}
