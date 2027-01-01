use super::install::temporary;
use super::*;

pub(super) const SIDECAR: &str = "tapmyagent-continuation";
pub(super) const HOOKS: &str = "tapmyagent-desktop-live";
pub(super) fn hook_spec(command: String) -> Value {
    let handler = json!({"type":"command","command":command,"timeout":3});
    let mut hooks = json!({});
    for key in ["SessionStart", "PreInvocation", "PostInvocation", "Stop"] {
        hooks[key] = json!([handler]);
    }
    for key in ["PreToolUse", "PostToolUse"] {
        hooks[key] = json!([{"matcher":".*","hooks":[handler]}]);
    }
    hooks
}

fn save(path: &Path, original: Option<&[u8]>, value: &Value) -> Result<()> {
    let tmp = temporary(path.parent().context("配置路径无效")?);
    let result = (|| -> Result<()> {
        let mut body = serde_json::to_vec_pretty(value)?;
        body.push(b'\n');
        create(&tmp, &body)?;
        ensure!(
            load(path)?.as_deref() == original,
            "AGY 配置刚刚变化，请重试"
        );
        fs::rename(&tmp, path)?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}
fn flag(path: &Path, enabled: bool) -> Result<()> {
    if exists(path)? {
        private(path, false)?;
        if !enabled {
            fs::remove_file(path)?;
        }
    } else if enabled {
        create(path, b"")?;
    }
    Ok(())
}
impl Config {
    pub(super) fn sidecar_spec(&self) -> Value {
        json!({"display_name":"TapMyAgent · 桌面续聊","command":self.bin,"args":["sidecar"],"restart_policy":"never"})
    }
    pub(super) fn rust_hooks(&self) -> Result<Value> {
        let escaped = self
            .bin
            .to_str()
            .context("安装路径无效")?
            .replace('\'', "'\"'\"'");
        Ok(hook_spec(format!("'{escaped}' agy-hook")))
    }
    pub(super) fn receipt_stats(&self) -> Result<Value> {
        let db = Connection::open_with_flags(
            self.database()?,
            rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
        )?;
        if !db.table_exists(None, "agy_delivery")? {
            return Ok(json!([]));
        }
        if !db.table_exists(None, "agy_request")? {
            db.execute_batch("CREATE TEMP TABLE agy_request(device,client,model,created,failure)")?;
        }
        let mut stmt=db.prepare("SELECT status,count(*),count(created),min(created),max(created),
            sum(length(cast(coalesce(device,'')||coalesce(client,'')||coalesce(thread,'')||
                coalesce(project,'')||coalesce(revision,'')||coalesce(step,'')||coalesce(digest,'')||
                status||coalesce(model,'')||coalesce(created,'')||coalesce(failure,'') AS blob)))
            FROM agy_delivery LEFT JOIN agy_request USING(device,client) GROUP BY status ORDER BY status")?;
        let rows=stmt.query_map([],|r|Ok(json!({
            "status":r.get::<_,String>(0)?,"count":r.get::<_,i64>(1)?,"dated":r.get::<_,i64>(2)?,
            "first":r.get::<_,Option<i64>>(3)?,"last":r.get::<_,Option<i64>>(4)?,"payloadBytes":r.get::<_,i64>(5)?
        })))?.collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(json!(rows))
    }

    pub(super) fn receipts(&self, resolve: Option<(&str, &str, &str)>) -> Result<()> {
        let mut db = Connection::open(self.database()?)?;
        if let Some((device, id, status)) = resolve {
            ensure!(matches!(status, "confirmed" | "cancelled"));
            let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
            let changed=tx.execute("UPDATE agy_delivery SET status=? WHERE device=? AND client=? AND status IN ('unknown','submitted','sending')",params![status,device,id])?;
            ensure!(changed == 1, "没有唯一的待核对消息");
            tx.commit()?;
            println!("已记录人工核对结果，没有重发");
        } else {
            if !db.table_exists(None, "agy_delivery")? {
                return Ok(());
            }
            let sql = if db.table_exists(None, "agy_request")? {
                "SELECT device,client,thread,status,unixepoch()-created,failure
                 FROM agy_delivery LEFT JOIN agy_request USING(device,client)
                 WHERE status IN ('unknown','sending','submitted')"
            } else {
                "SELECT device,client,thread,status,NULL,NULL FROM agy_delivery
                 WHERE status IN ('unknown','sending','submitted')"
            };
            let mut query = db.prepare(sql)?;
            let mut rows = query.query([])?;
            while let Some(row) = rows.next()? {
                let (device, client, thread, status): (String, String, String, String) =
                    (row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?);
                let age = row
                    .get::<_, Option<i64>>(4)?
                    .map(|n| format!("{}s", n.max(0)))
                    .unwrap_or_else(|| "-".into());
                let failure = row
                    .get::<_, Option<String>>(5)?
                    .unwrap_or_else(|| "-".into());
                println!(
                    "设备 {device} 消息 {client} 会话 {thread} {status} 等待 {age} 最近异常 {failure}"
                );
            }
        }
        Ok(())
    }
    pub(super) fn verify_extension(&self) -> Result<()> {
        ensure!(
            self.base.join("antigravity/bin/agentapi").is_file(),
            "未找到桌面扩展组件"
        );
        let out = Command::new("/usr/bin/plutil")
            .args(["-extract", "CFBundleShortVersionString", "raw"])
            .arg(&self.plist)
            .output()?;
        ensure!(
            out.status.success() && String::from_utf8_lossy(&out.stdout).trim() == self.version,
            "AGY 桌面版本未验证"
        );
        Ok(())
    }
    pub(super) fn hooks(&self, enable: bool) -> Result<()> {
        let cfg = self.base.join("config/hooks.json");
        let marker = self.state.join("agy-hooks-enabled");
        if enable {
            private(&self.state.join("agy-enabled"), false).context("请先启用 AGY 桌面续聊")?;
        } else {
            flag(&marker, false)?;
        }
        ensure!(!self.base.join("config").is_symlink(), "Hook 配置路径异常");
        let original = load(&cfg)?;
        let mut data: Value = serde_json::from_slice(original.as_deref().unwrap_or(b"{}"))?;
        let map = data.as_object_mut().context("不支持的 Hook 配置")?;
        let hooks = self.rust_hooks()?;
        if let Some(entry) = map.get(HOOKS) {
            ensure!(entry == &hooks, "同名 Hook 已修改，未覆盖");
        } else if !enable {
            return Ok(());
        }
        if enable {
            map.insert(HOOKS.to_owned(), hooks);
        } else {
            map.remove(HOOKS);
        }
        save(&cfg, original.as_deref(), &data)?;
        if enable {
            flag(&marker, true)?;
        }
        println!(
            "{}",
            if enable {
                "已安装原生 Hook，请重新加载 AGY"
            } else {
                "已移除 TapMyAgent Hook"
            }
        );
        Ok(())
    }
    pub(super) fn mode(&self, enable: bool) -> Result<()> {
        let marker = self.state.join("agy-enabled");
        let cfg = self.base.join("config/config.json");
        let parent = self.base.join("config/sidecars");
        let folder = parent.join(SIDECAR);
        let spec = folder.join("sidecar.json");
        if !enable {
            flag(&marker, false)?;
            self.hooks(false)?;
        }
        ensure!(
            !self.base.join("config").is_symlink() && !folder.is_symlink() && !parent.is_symlink(),
            "扩展目录异常"
        );
        let installed = exists(&folder)?;
        if !installed && !enable {
            return Ok(());
        }
        private(&cfg, false)?;
        let original = fs::read(&cfg)?;
        let mut data: Value = serde_json::from_slice(&original)?;
        let entries = data
            .as_object_mut()
            .context("未知 AGY 配置")?
            .entry("sidecars")
            .or_insert_with(|| json!({}))
            .as_object_mut()
            .context("未知的 AGY 扩展配置")?;
        let settings = self.sidecar_spec();
        if installed {
            private(&folder, true)?;
            private(&spec, false)?;
            ensure!(
                serde_json::from_slice::<Value>(&fs::read(&spec)?)? == settings,
                "已有其他同名扩展，未修改"
            );
        } else {
            ensure!(!entries.contains_key(SIDECAR), "已有同名配置，未修改");
        }
        if enable {
            let entry = entries.entry(SIDECAR).or_insert_with(|| json!({}));
            ensure!(entry.is_object(), "未知的 AGY 扩展配置");
            entry["enabled"] = json!(true);
            if !installed {
                private_dir(&folder)?;
                create(&spec, &serde_json::to_vec(&settings)?)?;
            }
            flag(&marker, true)?;
        } else {
            entries.remove(SIDECAR);
        }
        if let Err(e) = save(&cfg, Some(&original), &data) {
            flag(&marker, false)?;
            return Err(e);
        }
        if !enable {
            fs::remove_file(spec)?;
            fs::remove_dir(folder)?;
            println!("已停止桌面续聊并移除本扩展，保留桌面会话");
        } else {
            println!("已配置 AGY 桌面续聊，操作设备可在普通项目原会话发送文本");
        }
        Ok(())
    }
}
