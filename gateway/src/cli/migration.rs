// Only the explicit migrate/rust-backout commands enter this module. The
// legacy program tree, TLS, device database and AGY receipts stay in place.
mod store;
use super::agy::{HOOKS, SIDECAR, hook_spec};
use super::install::temporary;
use super::*;

struct Change {
    file: PathBuf,
    before: Option<Vec<u8>>,
    after: Option<Vec<u8>>,
    executable: bool,
}
impl Change {
    fn new(path: &Path, before: Option<Vec<u8>>, after: Option<Vec<u8>>) -> Self {
        Self {
            file: path.to_owned(),
            before,
            after,
            executable: false,
        }
    }
    fn apply(&self, reverse: bool) -> Result<()> {
        let (from, to) = if reverse {
            (&self.after, &self.before)
        } else {
            (&self.before, &self.after)
        };
        ensure!(
            &load(&self.file)? == from,
            "切换期间配置发生变化 {}",
            self.file.display()
        );
        match to {
            Some(bytes) => {
                let tmp = temporary(self.file.parent().context("路径无效")?);
                let result = (|| -> Result<()> {
                    create(&tmp, bytes)?;
                    if self.executable {
                        fs::set_permissions(&tmp, fs::Permissions::from_mode(0o700))?;
                    }
                    if from.is_none() {
                        // Publish a complete backup/marker without replacing a newly created file.
                        fs::hard_link(&tmp, &self.file)?;
                        let _ = fs::remove_file(&tmp);
                    } else {
                        ensure!(&load(&self.file)? == from, "切换期间文件发生变化");
                        fs::rename(&tmp, &self.file)?;
                    }
                    Ok(())
                })();
                if result.is_err() {
                    let _ = fs::remove_file(tmp);
                }
                result
            }
            None => Ok(fs::remove_file(&self.file)?),
        }
    }
}
fn commit(changes: Vec<Change>) -> Result<()> {
    for (i, change) in changes.iter().enumerate() {
        if let Err(error) = change.apply(false) {
            for applied in changes[..i].iter().rev() {
                applied
                    .apply(true)
                    .context("回退时文件发生变化，请核对安装备份后再启动")?;
            }
            return Err(error);
        }
    }
    Ok(())
}
fn shell_quote(path: &Path) -> Result<String> {
    let s = path.to_str().context("路径无效")?;
    if s.bytes()
        .all(|b| b.is_ascii_alphanumeric() || b"_@%+=:,./-".contains(&b))
    {
        return Ok(s.to_owned());
    }
    Ok(format!("'{}'", s.replace('\'', "'\"'\"'")))
}

struct Legacy {
    bun: PathBuf,
    node: PathBuf,
}

impl Legacy {
    fn read(c: &Config) -> Result<Self> {
        ensure!(exists(&c.app.join("config.json"))?, "缺少原配置");
        let config = Config::settings(&c.app)?;
        let path = |key: &str| -> Result<PathBuf> {
            let value = config
                .get(key)
                .and_then(Value::as_str)
                .context("缺少原程序路径")?;
            let path = if let Some(relative) = value.strip_prefix("~/") {
                ensure!(!relative.starts_with('/'), "原程序路径无效");
                c.home.join(relative)
            } else {
                PathBuf::from(value)
            };
            ensure!(
                path.is_absolute() && path.file_name().is_some(),
                "原程序路径无效"
            );
            Ok(path)
        };
        Ok(Self {
            bun: path("bun")?,
            node: path("node")?,
        })
    }
}

fn check_python(bytes: &[u8]) -> Result<&str> {
    let script = std::str::from_utf8(bytes).context("原命令不是 Python 脚本")?;
    ensure!(
        script
            .lines()
            .next()
            .is_some_and(|s| s.starts_with("#!") && s.contains("python"))
            && script.contains(LABEL),
        "未识别原 TapMyAgent 安装"
    );
    Ok(script)
}

struct SwitchLock(fs::File);

impl Drop for SwitchLock {
    fn drop(&mut self) {
        // Release even if a concurrently spawned child still holds a duplicate fd.
        let _ = self.0.unlock();
    }
}

impl Config {
    fn switch_lock(&self) -> Result<SwitchLock> {
        ensure!(cfg!(target_os = "macos"), "请在 Mac 上切换");
        private(&self.state, true)?;
        private(&self.app, true)?;
        ensure!(
            fs::read_link(self.link())? == self.bin,
            "命令链接不属于本安装"
        );
        let lock = fs::File::open(&self.app)?;
        lock.try_lock().context("另一项切换正在进行")?;
        Ok(SwitchLock(lock))
    }
    fn prepare_switch(&self) -> Result<()> {
        self.require_stopped()?;
        if exists(&self.state.join("agy-enabled"))?
            || exists(&self.state.join("agy-hooks-enabled"))?
        {
            ensure!(!self.desktop().running(), "请先退出 AGY，避免旧扩展重连");
        }
        ensure!(
            !exists(&self.state.join("agy-connected"))?,
            "AGY 通道仍在连接"
        );
        Ok(())
    }
    fn legacy_plist(&self, legacy: &Legacy) -> Result<plist::Value> {
        let mut p = plist::Value::from_reader_xml(self.plist_bytes()?.as_slice())?;
        let d = p.as_dictionary_mut().context("登录项格式错误")?;
        let Legacy { bun, node } = legacy;
        d.insert(
            "ProgramArguments".to_string(),
            plist::Value::Array(vec![
                bun.display().to_string().into(),
                "--no-env-file".into(),
                self.app.join("src/gateway.ts").display().to_string().into(),
            ]),
        );
        d.get_mut("EnvironmentVariables")
            .and_then(|v| v.as_dictionary_mut())
            .context("环境配置无效")?
            .insert(
                "PATH".to_owned(),
                format!(
                    "{}:{}:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin",
                    node.parent().context("Node 路径无效")?.display(),
                    bun.parent().context("Bun 路径无效")?.display()
                )
                .into(),
            );
        Ok(p)
    }
    // Only replace the managed entry. Other hooks may have changed since migration.
    fn extension_changes(
        &self,
        legacy: &Legacy,
        changes: &mut Vec<Change>,
        saved: &mut Value,
        restore: bool,
    ) -> Result<()> {
        let cfg = self.base.join("config");
        let sidecars = cfg.join("sidecars");
        let folder = sidecars.join(SIDECAR);
        ensure!(
            !self.base.is_symlink()
                && !cfg.is_symlink()
                && !sidecars.is_symlink()
                && !folder.is_symlink(),
            "扩展目录异常"
        );
        let spec = folder.join("sidecar.json");
        let hooks = cfg.join("hooks.json");
        let enabled = exists(&self.state.join("agy-enabled"))?;
        let live = exists(&self.state.join("agy-hooks-enabled"))?;
        ensure!(
            enabled == exists(&folder)? && (!live || enabled),
            "AGY 标记与配置不一致"
        );
        if restore {
            ensure!(
                enabled == saved["enabled"] && live == saved["live"],
                "请先恢复切换前的 AGY 与 Hook 启用状态"
            );
        } else {
            saved["enabled"] = json!(enabled);
            saved["live"] = json!(live);
        }
        let entries = load(&hooks)?;
        let mut data: Value = serde_json::from_slice(entries.as_deref().unwrap_or(b"{}"))?;
        ensure!(
            data.is_object() && live == data.get(HOOKS).is_some(),
            "Hook 标记与配置不一致"
        );
        if !enabled {
            return Ok(());
        }
        private(&self.state.join("agy-enabled"), false)?;
        if live {
            private(&self.state.join("agy-hooks-enabled"), false)?;
        }
        let desktop_config = cfg.join("config.json");
        private(&desktop_config, false)?;
        let desktop: Value = serde_json::from_slice(&fs::read(desktop_config)?)?;
        ensure!(
            desktop["sidecars"][SIDECAR]["enabled"] == true,
            "AGY 扩展未启用"
        );
        private(&folder, true)?;
        private(&spec, false)?;
        let original = load(&spec)?.context("扩展配置缺失")?;
        let current: Value = serde_json::from_slice(&original)?;
        let sidecar = self.app.join("src/sidecar.ts");
        ensure!(sidecar.symlink_metadata()?.is_file(), "缺少原 Sidecar");
        let old = json!({
            "display_name":"TapMyAgent · 桌面续聊","command":legacy.bun,
            "args":["--no-env-file",sidecar],"restart_policy":"never"
        });
        let after = if restore {
            ensure!(current == self.sidecar_spec(), "同名 Sidecar 已修改");
            let bytes = hex::decode(saved["spec"].as_str().context("缺少扩展备份")?)?;
            ensure!(
                serde_json::from_slice::<Value>(&bytes)? == old,
                "原 Sidecar 备份或路径已变化"
            );
            bytes
        } else {
            ensure!(current == old, "同名 Sidecar 不属于原安装");
            saved["spec"] = json!(hex::encode(&original));
            serde_json::to_vec(&self.sidecar_spec())?
        };
        changes.push(Change::new(&spec, Some(original), Some(after)));
        if live {
            let script = self.app.join("src/agy-hook.ts");
            ensure!(script.symlink_metadata()?.is_file(), "缺少原 Hook");
            let old = hook_spec(format!(
                "{} --no-env-file {}",
                shell_quote(&legacy.bun)?,
                shell_quote(&script)?
            ));
            if restore {
                ensure!(
                    data[HOOKS] == self.rust_hooks()? && saved["hook"] == old,
                    "同名 Hook 或原备份已修改"
                );
                data[HOOKS] = old;
            } else {
                ensure!(data[HOOKS] == old, "同名 Hook 不属于原安装");
                saved["hook"] = old;
                data[HOOKS] = self.rust_hooks()?;
            }
            changes.push(Change::new(
                &hooks,
                entries,
                Some(serde_json::to_vec_pretty(&data)?),
            ));
        }
        Ok(())
    }
    // A stopped service cannot be probed. Check host and validity offline
    // against the same pinned chain used by the live TLS probe.
    fn check_migration_certificate(&self) -> Result<()> {
        use std::sync::Arc;
        use tokio_rustls::rustls::{
            RootCertStore,
            client::{WebPkiServerVerifier, danger::ServerCertVerifier},
            crypto::aws_lc_rs::default_provider,
            pki_types::{CertificateDer, ServerName, UnixTime, pem::PemObject},
        };
        let pem = self.pin()?;
        self.validate_certificate(&pem)?;
        let chain =
            CertificateDer::pem_slice_iter(&pem).collect::<std::result::Result<Vec<_>, _>>()?;
        let mut roots = RootCertStore::empty();
        roots.add(chain.last().context("缺少证书")?.clone())?;
        WebPkiServerVerifier::builder_with_provider(Arc::new(roots), Arc::new(default_provider()))
            .build()?
            .verify_server_cert(
                &chain[0],
                &chain[1..],
                &ServerName::try_from(self.host.clone())?,
                &[],
                UnixTime::now(),
            )
            .context("请检查网关证书的主机名和有效期")?;
        Ok(())
    }

    pub(super) fn migrate(&self, source: &Path, check_only: bool) -> Result<()> {
        let _lock = self.switch_lock()?;
        if !check_only {
            self.prepare_switch()?;
        }
        self.check_migration_certificate()?;
        store::check(self)?;
        let changes = self.plan(Some(source))?;
        if !check_only {
            commit(changes)?;
            println!("已切换到 Rust，尚未启动服务。请运行 tapmyagent doctor 后再启动网关和 AGY。");
        }
        Ok(())
    }
    pub(super) fn backout(&self) -> Result<()> {
        let _lock = self.switch_lock()?;
        self.prepare_switch()?;
        commit(self.plan(None)?)?;
        println!("已恢复 Python 入口，尚未启动服务。请运行 tapmyagent doctor 后再启动网关和 AGY。");
        Ok(())
    }
    fn plan(&self, source: Option<&Path>) -> Result<Vec<Change>> {
        private(&self.bin, false)?;
        let backup = self.app.join(".legacy-install.json");
        let marker = self.app.join(".rust-install");
        let restore = source.is_none();
        if restore {
            private(&marker, false)?;
            ensure!(fs::read(&marker)? == b"1\n", "Rust 安装标记异常");
        } else {
            ensure!(
                !exists(&marker)? && !exists(&backup)?,
                "已有 Rust 安装或备份，未覆盖"
            );
        }
        ensure!(self.bin.metadata()?.mode() & 0o100 != 0, "安装命令不可执行");
        ensure!(
            !self.auto().parent().context("登录项目录缺失")?.is_symlink(),
            "登录项目录异常"
        );
        let mut changes = Vec::new();
        let before = load(&self.bin)?.context("缺少原命令")?;
        let mut saved = json!({});
        let mut backup_bytes = None;
        let legacy = Legacy::read(self)?;
        ensure!(
            !self.app.join("src").is_symlink()
                && self
                    .app
                    .join("src/gateway.ts")
                    .symlink_metadata()?
                    .is_file(),
            "未找到原网关程序"
        );
        let newbin = if let Some(src) = source {
            let python = check_python(&before)?;
            saved["python"] = json!(python);
            saved["base"] = json!(self.base);
            let mut binary = Vec::new();
            std::io::Read::read_to_end(&mut super::install::open_binary(src)?, &mut binary)?;
            binary
        } else {
            private(&backup, false)?;
            backup_bytes = load(&backup)?;
            saved = serde_json::from_slice(backup_bytes.as_deref().context("缺少原安装备份")?)?;
            ensure!(
                saved["base"] == json!(self.base),
                "AGY 路径已变化，请先恢复原路径"
            );
            let original = saved["python"]
                .as_str()
                .context("缺少 Python 备份")?
                .as_bytes();
            check_python(original)?;
            original.to_vec()
        };
        let legacy_plist = self.legacy_plist(&legacy)?;
        for (name, file) in [("auto", self.auto()), ("manual", self.manual())] {
            let existing = load(&file)?;
            let Some(ref bytes) = existing else {
                ensure!(
                    !restore || saved[name].is_null(),
                    "登录项已移除，请检查原备份"
                );
                continue;
            };
            private(&file, false)?;
            let target = if restore {
                ensure!(self.owned(&file)?);
                match saved.get(name) {
                    None => None, // Created by Rust after the original switch.
                    Some(v) => {
                        let bytes = hex::decode(v.as_str().context("登录项备份格式无效")?)?;
                        ensure!(
                            plist::Value::from_reader(std::io::Cursor::new(&bytes))?
                                == legacy_plist,
                            "登录项备份或原程序路径已变化"
                        );
                        Some(bytes)
                    }
                }
            } else {
                ensure!(
                    plist::Value::from_reader(std::io::Cursor::new(bytes))? == legacy_plist,
                    "同名登录项不属于原安装"
                );
                saved[name] = json!(hex::encode(bytes));
                Some(self.plist_bytes()?)
            };
            changes.push(Change::new(&file, existing, target));
        }
        self.extension_changes(&legacy, &mut changes, &mut saved, restore)?;
        let command = Change {
            file: self.bin.clone(),
            before: Some(before),
            after: Some(newbin),
            executable: true,
        };
        if restore {
            changes.push(command);
            changes.push(Change::new(&marker, Some(b"1\n".to_vec()), None));
            changes.push(Change::new(&backup, backup_bytes, None));
        } else {
            changes.insert(
                0,
                Change::new(&backup, None, Some(serde_json::to_vec(&saved)?)),
            );
            changes.push(Change::new(&marker, None, Some(b"1\n".to_vec())));
            changes.push(command);
        }
        Ok(changes)
    }
}

#[cfg(test)]
mod tests;
