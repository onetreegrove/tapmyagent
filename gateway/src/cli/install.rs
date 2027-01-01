use super::*;
use std::{io, os::unix::fs::symlink};
use uuid::Uuid;

pub(super) fn temporary(dir: &Path) -> PathBuf {
    dir.join(format!(".tapmyagent-{}", Uuid::new_v4()))
}

// A PKG supplies a root-owned executable. User state still requires the current uid.
pub(super) fn open_binary(src: &Path) -> Result<fs::File> {
    let input = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(src)?;
    let m = input.metadata()?;
    ensure!(
        m.is_file()
            && (m.uid() == 0 || m.uid() == unsafe { libc::getuid() })
            && m.mode() & 0o111 != 0
            && m.mode() & 0o022 == 0,
        "需要受信任的本机可执行文件"
    );
    Ok(input)
}

fn copy_binary(src: &Path, dst: &Path) -> Result<()> {
    let mut input = open_binary(src)?;
    let mut output = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o700)
        .open(dst)?;
    io::copy(&mut input, &mut output)?;
    output.sync_all()?;
    Ok(())
}
impl Config {
    pub(super) fn link(&self) -> PathBuf {
        self.home.join(".local/bin/tapmyagent")
    }
    pub(super) fn installed(&self) -> Result<()> {
        private(&self.state, true)?;
        private(&self.app, true)?;
        private(&self.bin, false)?;
        private(&self.app.join(".rust-install"), false).context("请先安装 Rust 网关")?;
        ensure!(
            env::current_exe()?.canonicalize()? == self.bin.canonicalize()?,
            "请使用已安装的 tapmyagent 命令"
        );
        Ok(())
    }
    // A missing directory explicitly selects first-use generation. Never replace an existing identity.
    fn generate_identity(&self) -> Result<()> {
        let kind = if self.host.parse::<std::net::Ipv4Addr>().is_ok() {
            "IP"
        } else {
            ensure!(
                self.host.bytes().any(|b| b.is_ascii_alphabetic()),
                "无效的 IP 地址"
            );
            "DNS"
        };
        fs::create_dir_all(self.tls.parent().context("缺少证书父目录")?)?;
        fs::create_dir(&self.tls)?;
        let config = self.tls.join("gateway.cnf");
        let data = format!(
            "[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=ext\n[dn]\nCN=TapMyAgent\n[ext]\nsubjectAltName={kind}:{}\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n",
            self.host
        );
        create(&config, data.as_bytes())?;
        let result = Command::new("/usr/bin/openssl")
            .current_dir(&self.tls)
            .args([
                "req",
                "-config",
                "gateway.cnf",
                "-x509",
                "-newkey",
                "rsa:3072",
                "-nodes",
                "-days",
                "825",
                "-keyout",
                "tls.key",
                "-out",
                "tls.pem",
            ])
            .output()?;
        fs::remove_file(config)?;
        ensure!(result.status.success(), "生成证书失败，请检查证书目录");
        println!("已生成本机自签名证书，配对时请核对指纹。");
        Ok(())
    }

    pub(super) fn setup(&self, source: &Path, local: &[u8]) -> Result<()> {
        ensure!(cfg!(target_os = "macos"), "请在 Mac 上安装");
        self.available()?;
        let settings: Value = serde_json::from_slice(local)?;
        ensure!(
            settings["host"].is_string() && settings["tlsDirectory"].is_string(),
            "请明确指定 host 和 tlsDirectory"
        );
        if !exists(&self.tls)? {
            self.generate_identity()?;
        }
        let pin = load(&self.tls.join("tls.pem"))?.context("缺少 tls.pem")?;
        self.validate_certificate(&pin)?;
        self.place(source, Some(local), &pin)?;
        println!(
            "安装完成，服务尚未启动。检查环境请运行 {} doctor",
            self.link().display()
        );
        Ok(())
    }
    fn available(&self) -> Result<()> {
        for path in [
            self.link(),
            self.app.clone(),
            self.state.join("src"),
            self.state.join("tapmyagent"),
            self.auto(),
            self.manual(),
        ] {
            ensure!(
                !exists(&path)?,
                "检测到现有安装或同名路径，未覆盖 {}",
                path.display()
            );
        }
        Ok(())
    }
    pub(super) fn place(&self, source: &Path, local: Option<&[u8]>, pin: &[u8]) -> Result<()> {
        self.available()?;
        private_dir(&self.state)?;
        let link = self.link();
        fs::create_dir_all(link.parent().context("安装路径无效")?)?;
        let stage = temporary(&self.state);
        private_dir(&stage)?;
        let result = (|| -> Result<()> {
            copy_binary(source, &stage.join("tapmyagent"))?;
            create(&stage.join(".rust-install"), b"1\n")?;
            create(&stage.join("mac-public.pem"), pin)?;
            if let Some(local) = local {
                create(&stage.join("config.local.json"), local)?;
            }
            self.available()?;
            fs::rename(&stage, &self.app)?;
            if let Err(e) = symlink(&self.bin, &link) {
                fs::rename(&self.app, &stage)?;
                return Err(e.into());
            }
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_dir_all(stage);
        }
        result
    }
    // Both renames operate within the same private directory. The active
    // executable remains intact until its replacement has been copied and checked.
    pub(super) fn update(&self, source: Option<&Path>) -> Result<()> {
        let backup = self.app.join("tapmyagent.previous");
        if exists(&backup)? {
            private(&backup, false)?;
        }
        let src = source.unwrap_or(&backup);
        ensure!(src.is_absolute(), "请指定可执行文件的绝对路径");
        let stage = temporary(&self.app);
        let previous = temporary(&self.app);
        let result = (|| -> Result<()> {
            copy_binary(src, &stage)?;
            let output = Command::new(&stage).arg("--version").output()?;
            ensure!(
                output.status.success() && output.stdout.starts_with(b"tapmyagent "),
                "候选程序自检失败，已保留当前版本"
            );
            fs::hard_link(&self.bin, &previous)?;
            fs::rename(&previous, &backup)?;
            fs::rename(&stage, &self.bin)?;
            println!(
                "已切换到 {}，服务未启动",
                String::from_utf8_lossy(&output.stdout).trim()
            );
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(previous);
            let _ = fs::remove_file(stage);
        }
        result
    }
}
