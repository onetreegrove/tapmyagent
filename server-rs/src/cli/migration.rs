// Only the explicit migrate/rust-backout commands enter this module. The
// legacy program tree, TLS, device database and AGY receipts stay in place.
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
                    ensure!(&load(&self.file)? == from, "切换期间文件发生变化");
                    fs::rename(&tmp, &self.file)?;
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

impl Config {
    pub(super) fn prepare_switch(&self) -> Result<()> {
        ensure!(cfg!(target_os = "macos"), "请在 Mac 上切换");
        self.require_stopped()?;
        private(&self.state, true)?;
        private(&self.app, true)?;
        if exists(&self.state.join("agy-enabled"))?
            || exists(&self.state.join("agy-hooks-enabled"))?
        {
            ensure!(!self.desktop().running(), "请先退出 AGY，避免旧扩展重连");
        }
        ensure!(
            !self.state.join("agy-connected").exists(),
            "AGY 通道仍在连接"
        );
        ensure!(
            fs::read_link(self.home.join(".local/bin/tapmyagent"))? == self.bin,
            "命令链接不属于本安装"
        );
        Ok(())
    }
    fn legacy_path(&self, key: &str) -> Result<PathBuf> {
        let mut config: Value =
            serde_json::from_slice(&load(&self.app.join("config.json"))?.context("缺少原配置")?)?;
        if let Some(local) = load(&self.app.join("config.local.json"))? {
            config
                .as_object_mut()
                .context("原配置格式错误")?
                .extend(serde_json::from_slice::<serde_json::Map<String, Value>>(
                    &local,
                )?);
        }
        let value = config[key].as_str().context("缺少原程序路径")?;
        let path = value
            .strip_prefix("~/")
            .map(|s| self.home.join(s))
            .unwrap_or_else(|| value.into());
        ensure!(path.is_absolute(), "原程序路径无效");
        Ok(path)
    }
    pub(super) fn legacy_plist(&self) -> Result<plist::Value> {
        let mut p = plist::Value::from_reader_xml(self.plist_bytes()?.as_slice())?;
        let d = p.as_dictionary_mut().context("登录项格式错误")?;
        let bun = self.legacy_path("bun")?;
        let node = self.legacy_path("node")?;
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
        changes: &mut Vec<Change>,
        saved: &mut Value,
        restore: bool,
    ) -> Result<()> {
        let cfg = self.base.join("config");
        let sidecars = cfg.join("sidecars");
        let folder = sidecars.join(SIDECAR);
        ensure!(
            !cfg.is_symlink() && !sidecars.is_symlink() && !folder.is_symlink(),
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
        let mut entries = load(&hooks)?;
        let mut data: Value = serde_json::from_slice(entries.as_deref().unwrap_or(b"{}"))?;
        ensure!(
            data.is_object() && live == data.get(HOOKS).is_some(),
            "Hook 标记与配置不一致"
        );
        if !enabled {
            return Ok(());
        }
        private(&folder, true)?;
        private(&spec, false)?;
        let original = load(&spec)?.context("扩展配置缺失")?;
        let current: Value = serde_json::from_slice(&original)?;
        let after = if restore {
            ensure!(current == self.sidecar_spec(), "同名 Sidecar 已修改");
            hex::decode(saved["spec"].as_str().context("缺少扩展备份")?)?
        } else {
            let old = json!({"display_name":"TapMyAgent · 桌面续聊","command":self.legacy_path("bun")?,"args":["--no-env-file",self.app.join("src/sidecar.ts")],"restart_policy":"never"});
            ensure!(current == old, "同名 Sidecar 不属于原安装");
            saved["spec"] = json!(hex::encode(&original));
            serde_json::to_vec(&self.sidecar_spec())?
        };
        changes.push(Change::new(&spec, Some(original), Some(after)));
        if live {
            if restore {
                ensure!(
                    data[HOOKS] == self.rust_hooks()? && saved["hook"].is_object(),
                    "同名 Hook 已修改或备份缺失"
                );
                data[HOOKS] = saved["hook"].clone();
            } else {
                let old = hook_spec(format!(
                    "{} --no-env-file {}",
                    shell_quote(&self.legacy_path("bun")?)?,
                    shell_quote(&self.app.join("src/agy-hook.ts"))?
                ));
                ensure!(data[HOOKS] == old, "同名 Hook 不属于原安装");
                saved["hook"] = old;
                data[HOOKS] = self.rust_hooks()?;
            }
            changes.push(Change::new(
                &hooks,
                entries.take(),
                Some(serde_json::to_vec_pretty(&data)?),
            ));
        }
        Ok(())
    }
    pub(super) fn migrate(&self, source: &Path) -> Result<()> {
        self.check_certificate()?;
        self.switch(Some(source))
    }
    pub(super) fn backout(&self) -> Result<()> {
        self.switch(None)
    }
    pub(super) fn check_switch(&self, source: &Path) -> Result<()> {
        self.check_certificate()?;
        private(&self.state, true)?;
        private(&self.app, true)?;
        ensure!(
            fs::read_link(self.home.join(".local/bin/tapmyagent"))? == self.bin,
            "命令链接不属于本安装"
        );
        self.plan(Some(source))?;
        Ok(())
    }
    pub(super) fn switch(&self, source: Option<&Path>) -> Result<()> {
        commit(self.plan(source)?)?;
        println!("已切换程序，服务尚未启动。请运行 tapmyagent doctor 并重新启动网关和 AGY。");
        Ok(())
    }
    fn plan(&self, source: Option<&Path>) -> Result<Vec<Change>> {
        private(&self.bin, false)?;
        let backup = self.app.join(".legacy-install.json");
        let marker = self.app.join(".rust-install");
        let restore = source.is_none();
        let mut changes = Vec::new();
        let before = load(&self.bin)?.context("缺少原命令")?;
        let mut saved = json!({});
        let newbin = if let Some(src) = source {
            ensure!(
                !exists(&marker)? && !exists(&backup)?,
                "已有 Rust 安装或备份，未覆盖"
            );
            let python = std::str::from_utf8(&before)?;
            ensure!(
                python.starts_with("#!")
                    && python.contains("com.tapmyagent.server")
                    && self.app.join("src/gateway.ts").is_file(),
                "未识别原 TapMyAgent 安装"
            );
            saved["python"] = json!(python);
            saved["base"] = json!(self.base);
            load(src)?.context("缺少 Rust 命令")?
        } else {
            private(&backup, false)?;
            saved = serde_json::from_slice(&fs::read(&backup)?)?;
            ensure!(
                saved["base"] == json!(self.base),
                "AGY 路径已变化，请先恢复原路径"
            );
            saved["python"]
                .as_str()
                .context("缺少 Python 备份")?
                .as_bytes()
                .to_vec()
        };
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
                saved[name].as_str().map(hex::decode).transpose()?
            } else {
                ensure!(
                    plist::Value::from_reader(std::io::Cursor::new(bytes))?
                        == self.legacy_plist()?,
                    "同名登录项不属于原安装"
                );
                saved[name] = json!(hex::encode(bytes));
                Some(self.plist_bytes()?)
            };
            changes.push(Change::new(&file, existing, target));
        }
        self.extension_changes(&mut changes, &mut saved, restore)?;
        let command = Change {
            file: self.bin.clone(),
            before: Some(before),
            after: Some(newbin),
            executable: true,
        };
        if restore {
            changes.push(command);
            changes.push(Change::new(&marker, Some(b"1\n".to_vec()), None));
            changes.push(Change::new(
                &backup,
                Some(serde_json::to_vec(&saved)?),
                None,
            ));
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
mod tests {
    use super::*;
    #[test]
    fn concurrent_edit_rolls_back_applied_changes_only() -> Result<()> {
        let dir = temporary(&env::temp_dir());
        private_dir(&dir)?;
        let first = dir.join("first");
        let second = dir.join("second");
        create(&first, b"old")?;
        create(&second, b"concurrent edit")?;
        let pending = [first.clone(), second.clone()]
            .into_iter()
            .map(|p| Change::new(&p, Some(b"old".to_vec()), Some(b"new".to_vec())))
            .collect();
        assert!(commit(pending).is_err());
        assert_eq!(fs::read(first)?, b"old");
        assert_eq!(fs::read(second)?, b"concurrent edit");
        fs::remove_dir_all(dir)?;
        Ok(())
    }
}
