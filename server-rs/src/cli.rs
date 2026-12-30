mod updates;
// macOS service administration. Installation never starts a service or
// registers a desktop extension. All paths belong to the invoking user.
mod agy;
mod install;
mod launch;
mod migration;
#[cfg(test)]
mod tests;
use crate::{desktop::Desktop, private, registry::Registry};
use anyhow::{Context, Result, bail, ensure};
use rusqlite::{Connection, TransactionBehavior, params};
use serde_json::{Value, json};
use std::{
    env,
    fs::{self, OpenOptions},
    io::Write,
    os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    process::Command,
    time::Duration,
};

const DEFAULTS: &str = include_str!(concat!(env!("OUT_DIR"), "/defaults.json"));
#[cfg(all(feature = "distribution", not(test)))]
const PIN: &[u8] = &[];
#[cfg(any(not(feature = "distribution"), test))]
const PIN: &[u8] = include_bytes!("../../android/app/src/preview/res/raw/codex_share.pem");
const LABEL: &str = "com.tapmyagent.server";
const HELP: &str = "tapmyagent setup [config.local.json] | migrate | rust-backout | update [--check] | upgrade /path/to/tapmyagent | rollback | doctor | check | --version | --help | engines | start | install | status | pair [--read-only] | devices | revoke ID | restart | stop | uninstall | logs | agy-enable | agy-disable | agy-hooks-enable | agy-hooks-disable | agy-pending | agy-stats | agy-resolve DEVICE ID confirmed|cancelled";

struct Config {
    home: PathBuf,
    state: PathBuf,
    app: PathBuf,
    bin: PathBuf,
    base: PathBuf,
    plist: PathBuf,
    version: String,
    shared: PathBuf,
    tls: PathBuf,
    host: String,
    port: u16,
    engines: Option<Vec<String>>,
}

fn home() -> Result<PathBuf> {
    let path = PathBuf::from(env::var_os("HOME").context("缺少 HOME")?);
    ensure!(path.is_absolute(), "HOME 必须为绝对路径");
    Ok(path)
}
fn exists(path: &Path) -> Result<bool> {
    match path.symlink_metadata() {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e.into()),
    }
}
fn load(path: &Path) -> Result<Option<Vec<u8>>> {
    if !exists(path)? {
        return Ok(None);
    }
    let m = path.symlink_metadata()?;
    ensure!(
        m.is_file() && m.uid() == unsafe { libc::getuid() } && m.mode() & 0o022 == 0,
        "文件权限异常 {}",
        path.display()
    );
    Ok(Some(fs::read(path)?))
}
fn create(path: &Path, bytes: &[u8]) -> Result<()> {
    let mut f = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(path)?;
    f.write_all(bytes)?;
    f.sync_all()?;
    Ok(())
}
fn private_dir(path: &Path) -> Result<()> {
    if !exists(path)? {
        fs::create_dir_all(path)?;
        ensure!(path.symlink_metadata()?.is_dir());
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
    }
    private(path, true)
}
impl Config {
    fn read() -> Result<Self> {
        let home = home()?;
        let app = home.join("Library/Application Support/TapMyAgent/server");
        let local = app.join("config.local.json");
        // An explicitly migrated installation retains its original defaults.
        let Some(bytes) = load(&app.join("config.json"))? else {
            return Self::parse(home, load(&local)?.as_deref());
        };
        let mut settings = serde_json::from_slice::<serde_json::Map<String, Value>>(&bytes)?;
        if let Some(overrides) = load(&local)? {
            settings.extend(serde_json::from_slice::<serde_json::Map<String, Value>>(
                &overrides,
            )?);
        }
        Self::parse(home, Some(&serde_json::to_vec(&settings)?))
    }
    fn parse(home: PathBuf, local: Option<&[u8]>) -> Result<Self> {
        let state = home.join("Library/Application Support/TapMyAgent");
        let app = state.join("server");
        let bin = app.join("tapmyagent");
        let mut data: Value = serde_json::from_str(DEFAULTS)?;
        let version = data["desktopVersion"]
            .as_str()
            .context("缺少桌面版本")?
            .to_owned();
        if let Some(bytes) = local {
            let overrides = serde_json::from_slice::<serde_json::Map<String, Value>>(bytes)?;
            data.as_object_mut()
                .context("默认配置无效")?
                .extend(overrides);
        }
        let resolve = |key: &str| -> Result<PathBuf> {
            let raw = data[key]
                .as_str()
                .with_context(|| format!("缺少配置 {key}"))?;
            let p = if let Some(tail) = raw.strip_prefix("~/") {
                ensure!(!tail.starts_with('/'));
                home.join(tail)
            } else {
                PathBuf::from(raw)
            };
            ensure!(p.is_absolute(), "配置需要绝对路径 {key}");
            Ok(p)
        };
        let host = data["host"].as_str().context("缺少主机地址")?.to_owned();
        let port = data["port"]
            .as_u64()
            .and_then(|n| u16::try_from(n).ok())
            .unwrap_or(0);
        ensure!(
            !host.is_empty()
                && host
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b".-".contains(&b))
                && port > 0,
            "网关地址或端口无效"
        );
        let engines: Option<Vec<String>> = data
            .get("engines")
            .cloned()
            .map(serde_json::from_value)
            .transpose()?;
        if let Some(ids) = &engines {
            for id in ids {
                ensure!(
                    (1..=64).contains(&id.len())
                        && id.bytes().enumerate().all(|(i, b)| b.is_ascii_lowercase()
                            || b.is_ascii_digit()
                            || (i > 0 && b"_-".contains(&b))),
                    "引擎 ID 无效"
                );
            }
        }
        let shared = resolve("shared")?;
        let tls = if data.get("tlsDirectory").is_some() {
            resolve("tlsDirectory")?
        } else {
            shared.clone()
        };
        Ok(Self {
            base: resolve("desktopHome")?,
            plist: resolve("desktopPlist")?,
            version,
            home,
            state,
            app,
            bin,
            host,
            port,
            shared,
            tls,
            engines,
        })
    }
    fn desktop(&self) -> Desktop {
        Desktop {
            base: self.base.clone(),
            plist: self.plist.clone(),
            state: self.state.clone(),
            version: self.version.clone(),
            simulated: false,
        }
    }
    fn database(&self) -> Result<PathBuf> {
        let db = self.state.join("devices.sqlite");
        private(&db, false).context("未找到安全的设备库，请先启动网关")?;
        Ok(db)
    }
    fn diagnose(&self) {
        println!(
            "Codex · {}",
            if crate::codex::socket(&self.shared).is_ok() {
                "已发现本机私有套接字"
            } else {
                "共享实例不可用，请检查原服务"
            }
        );
        let d = self.desktop();
        match d.catalog() {
            Ok(v) => println!(
                "AGY 桌面 {} {} · 桌面索引 · {} 个项目 · {} 条会话",
                self.version,
                if d.running() { "在线" } else { "离线" },
                v["projects"].as_array().map_or(0, Vec::len),
                v["threads"].as_array().map_or(0, Vec::len)
            ),
            Err(_) => println!("AGY · 桌面数据或版本不兼容，已暂停读取"),
        }
        let api = self.base.join("antigravity/bin/agentapi");
        println!(
            "AGY · {} {}",
            if api
                .metadata()
                .is_ok_and(|m| m.is_file() && m.mode() & 0o111 != 0)
            {
                "可执行"
            } else {
                "未找到可执行的桌面 agentapi"
            },
            api.display()
        );
    }
    async fn list(&self) -> Result<()> {
        let list =
            crate::engines::list(self.desktop(), self.shared.clone(), self.engines.clone()).await?;
        for role in ["operator", "viewer"] {
            let items = list[role].as_array().context("引擎目录无效")?;
            println!(
                "{role} {}",
                if items.is_empty() {
                    "· 暂无可用引擎"
                } else {
                    ""
                }
            );
            for item in items {
                let get = |k: &str| item[k].as_str().unwrap_or("");
                let caps = item["capabilities"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                    .collect::<Vec<_>>()
                    .join(", ");
                println!("  {} ({}) {} {caps}", get("name"), get("id"), get("status"));
            }
        }
        Ok(())
    }
}

pub async fn run(args: &[String]) -> Result<()> {
    let words = args.iter().map(String::as_str).collect::<Vec<_>>();
    let cmd = words.as_slice();
    match cmd {
        [] | ["help" | "--help" | "-h"] => {
            println!("{HELP}");
            return Ok(());
        }
        ["--version"] => {
            println!("tapmyagent {}", env!("CARGO_PKG_VERSION"));
            return Ok(());
        }
        _ => {}
    }
    ensure!(unsafe { libc::getuid() } != 0, "请勿使用 sudo");
    if let ["setup"] | ["setup", _] = cmd {
        let local = words.get(1).map(|p| fs::read(*p)).transpose()?;
        let config = Config::parse(home()?, local.as_deref())?;
        return config.setup(&env::current_exe()?, local.as_deref());
    }
    let c = Config::read()?;
    if cmd == ["engines"] {
        return c.list().await;
    }
    if let ["doctor" | "check"] = cmd {
        c.check()?;
        c.diagnose();
        return c.status().await;
    }
    if cmd == ["status"] {
        return c.status().await;
    }
    if cmd == ["migrate", "--check"] {
        c.check_switch(&env::current_exe()?)?;
        if launch::active()? {
            c.require_ready().await?
        }
        println!("迁移预检通过，未修改安装或运行状态");
        return Ok(());
    }
    if cmd == ["migrate"] {
        c.prepare_switch()?;
        return c.migrate(&env::current_exe()?);
    }
    c.installed()?;
    match cmd {
        ["rust-backout"] => {
            c.prepare_switch()?;
            c.backout()?;
        }
        ["serve"] => {
            tokio::spawn(updates::monitor(c.app.clone()));
            c.check_certificate()?;
            let db = c.state.join("devices.sqlite");
            if exists(&db)? {
                private(&db, false)?
            }
            crate::gateway::production(c.desktop(), c.shared, c.tls, c.host, c.port, c.engines)
                .await?;
        }
        ["sidecar"] => crate::agy::sidecar(c.desktop()).await?,
        ["agy-hook"] => crate::hook::run(&c.state, &c.base).await,
        ["update-idle"] => updates::ensure_idle(&c).await?,
        ["update"] | ["update", "--check"] => {
            let apply = cmd.len() == 1;
            let lock = fs::File::open(&c.app)?;
            if apply {
                lock.try_lock().context("已有升级任务")?;
            }
            match updates::check(&c.app, apply)? {
                None => println!("当前通道没有新版本"),
                Some(v) if !apply => println!("发现 {v}，运行 tapmyagent update 升级"),
                Some(v) => println!("已更新至 {v}"),
            }
        }
        ["upgrade", src] => {
            c.require_stopped()?;
            c.update(Some(Path::new(src)))?
        }
        ["rollback"] => {
            c.require_stopped()?;
            c.update(None)?
        }
        ["start" | "install"] => c.start(cmd == ["install"]).await?,
        ["restart"] => {
            c.check()?;
            c.stop().await?;
            c.start(false).await?
        }
        ["stop" | "uninstall"] => {
            c.stop().await?;
            if cmd == ["uninstall"] {
                c.mode(false)?;
                for file in [c.auto(), c.manual()] {
                    if c.owned(&file)? {
                        fs::remove_file(file)?
                    }
                }
            }
            if exists(&c.state.join("devices.sqlite"))? {
                let mut db = Connection::open(c.database()?)?;
                let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
                tx.execute("DELETE FROM pairing", [])?;
                if cmd == ["uninstall"] {
                    tx.execute("DELETE FROM device", [])?;
                }
                tx.commit()?;
            }
            c.status().await?;
        }
        ["logs"] => {
            let log = c.state.join("gateway.log");
            if exists(&log)? {
                private(&log, false)?;
                ensure!(
                    Command::new("/usr/bin/tail")
                        .args(["-n", "30"])
                        .arg(log)
                        .status()?
                        .success()
                );
            }
        }
        ["pair"] | ["pair", "--read-only"] => {
            c.require_ready().await?;
            use sha2::{Digest, Sha256};
            use tokio_rustls::rustls::pki_types::{CertificateDer, pem::PemObject};
            let leaf = CertificateDer::from_pem_slice(&c.pin()?)?;
            let fingerprint = Sha256::digest(leaf.as_ref())
                .iter()
                .map(|b| format!("{b:02X}"))
                .collect::<Vec<_>>()
                .join(":");
            println!(
                "网关 wss://{}:{}\n证书 SHA-256 {fingerprint}",
                c.host, c.port
            );
            let viewer = words.len() == 2;
            let code = Registry::open(&c.database()?)?.issue(if viewer {
                "viewer"
            } else {
                "operator"
            })?;
            println!(
                "{}",
                if viewer {
                    "只读设备，仅可访问允许查看的引擎"
                } else {
                    "操作设备，可在已授权的引擎执行任务，仅限可信设备"
                }
            );
            println!("配对码仅供本人使用，5 分钟内有效一次。请勿转发或录屏。\n{code}");
        }
        ["devices"] => {
            for d in Registry::open(&c.database()?)?.devices()? {
                let t = chrono::DateTime::from_timestamp_millis(
                    d["created"].as_i64().context("无效时间")?,
                )
                .context("无效时间")?;
                println!(
                    "{} {} {}",
                    d["id"].as_str().unwrap_or(""),
                    d["role"].as_str().unwrap_or(""),
                    t.with_timezone(&chrono::Local).format("%Y-%m-%dT%H:%M:%S")
                );
            }
        }
        ["revoke", id] => {
            Registry::open(&c.database()?)?.revoke(id)?;
            println!("设备已撤销，同时作废未使用的配对码")
        }
        ["agy-stats"] => println!("{}", c.receipt_stats()?),
        ["agy-pending"] => c.receipts(None)?,
        [
            "agy-resolve",
            device,
            id,
            status @ ("confirmed" | "cancelled"),
        ] => {
            c.require_stopped()?;
            c.receipts(Some((device, id, status)))?
        }
        ["agy-hooks-enable" | "agy-hooks-disable"] => c.hooks(cmd == ["agy-hooks-enable"])?,
        ["agy-enable"] => {
            c.require_ready().await?;
            c.verify_extension()?;
            c.mode(true)?;
            for _ in 0..20 {
                if c.state.join("agy-connected").exists() {
                    println!("扩展已连接");
                    return Ok(());
                }
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
            println!("等待扩展连接，请检查 Mac 桌面上的扩展状态");
        }
        ["agy-disable"] => c.mode(false)?,
        _ => bail!("{HELP}"),
    }
    Ok(())
}
