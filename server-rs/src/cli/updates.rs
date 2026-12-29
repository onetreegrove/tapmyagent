use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use sha2::{Digest, Sha256};

const REPO: &str = "onetreegrove/tapmyagent";
const PUBLIC: &[u8] = include_bytes!("../../../android/app/src/main/res/raw/update_public.pem");
const INSTALL: &str = include_str!("../../../scripts/upgrade-local.sh");
const CURRENT: &str = env!("CARGO_PKG_VERSION");

fn version(name: &str) -> Result<u64> {
    let re =
        regex::Regex::new(r"^([0-9]{1,2})\.([0-9]{1,3})\.([0-9]{1,3})(?:-rc\.([1-9][0-9]?))?$")?;
    let caps = re.captures(name).context("版本号错误")?;
    let mut n = 0;
    for i in 1..4 {
        n = n * 1000 + caps[i].parse::<u64>()?;
    }
    let stage = match caps.get(4) {
        Some(v) => {
            let rc = v.as_str().parse::<u64>()?;
            ensure!(rc < 99);
            rc
        }
        None => 99,
    };
    Ok(n * 100 + stage)
}

fn download(url: &str, file: &Path, max: u64) -> Result<()> {
    let ok = Command::new("/usr/bin/curl")
        .args([
            "-q",
            "-fsSL",
            "--proto",
            "=https",
            "--connect-timeout",
            "10",
            "--max-time",
            "120",
            "--max-filesize",
            &max.to_string(),
            "-o",
        ])
        .arg(file)
        .arg(url)
        .status()?;
    ensure!(
        ok.success() && file.metadata()?.len() <= max,
        "无法下载更新，请检查 GitHub 连接"
    );
    Ok(())
}

fn verify(dir: &Path, envelope: &Value) -> Result<Value> {
    let decode = |key: &str| STANDARD.decode(envelope[key].as_str().unwrap_or_default());
    let payload = decode("payload")?;
    create(&dir.join("payload"), &payload)?;
    create(&dir.join("signature"), &decode("signature")?)?;
    create(&dir.join("public"), PUBLIC)?;
    ensure!(
        Command::new("/usr/bin/openssl")
            .current_dir(dir)
            .args([
                "dgst",
                "-sha256",
                "-verify",
                "public",
                "-signature",
                "signature",
                "payload"
            ])
            .output()?
            .status
            .success(),
        "更新签名无效"
    );
    Ok(serde_json::from_slice(&payload)?)
}

fn run(dir: &Path, apply: bool) -> Result<Option<String>> {
    let list = dir.join("list");
    download(
        &format!("https://api.github.com/repos/{REPO}/releases?per_page=30"),
        &list,
        4_000_000,
    )?;
    let releases: Vec<Value> = serde_json::from_slice(&fs::read(list)?)?;
    let current = version(CURRENT)?;
    let Some((code, v)) = releases
        .iter()
        .filter_map(|r| {
            let v = r["tag_name"].as_str()?.strip_prefix('v')?;
            if r["draft"] != false
                || (!CURRENT.contains("-rc.") && (v.contains("-rc.") || r["prerelease"] != false))
                || !r["assets"]
                    .as_array()?
                    .iter()
                    .any(|a| a["name"] == "update.json")
            {
                return None;
            }
            Some((version(v).ok()?, v))
        })
        .filter(|(n, _)| *n > current)
        .max()
    else {
        return Ok(None);
    };
    let root = format!("https://github.com/{REPO}/releases/download/v{v}");
    let meta = dir.join("update.json");
    download(&format!("{root}/update.json"), &meta, 65536)?;
    let info = verify(dir, &serde_json::from_slice(&fs::read(meta)?)?)?;
    ensure!(info["version"] == v && info["code"] == code);
    if apply {
        let arch = match env::consts::ARCH {
            "aarch64" => "arm64",
            "x86_64" => "x86_64",
            _ => bail!("不支持的架构"),
        };
        let pkg = dir.join("update.pkg");
        download(
            &format!("{root}/TapMyAgent-Mac-{v}-{arch}.pkg"),
            &pkg,
            200_000_000,
        )?;
        ensure!(
            info[arch] == hex::encode(Sha256::digest(fs::read(&pkg)?)),
            "安装包校验失败"
        );
        let expanded = dir.join("expanded");
        ensure!(
            Command::new("/usr/sbin/pkgutil")
                .arg("--expand-full")
                .arg(pkg)
                .arg(&expanded)
                .status()?
                .success()
        );
        let candidate = expanded.join("Payload/tapmyagent");
        let output = Command::new(&candidate).arg("--version").output()?;
        ensure!(output.status.success() && output.stdout == format!("tapmyagent {v}\n").as_bytes());
        ensure!(
            Command::new("/bin/bash")
                .args(["-c", INSTALL, "update"])
                .arg(candidate)
                .current_dir(dir)
                .status()?
                .success(),
            "升级未完成，请检查 status"
        );
    }
    Ok(Some(v.to_owned()))
}

pub(super) fn check(base: &Path, apply: bool) -> Result<Option<String>> {
    let dir = install::temporary(base);
    use std::os::unix::fs::DirBuilderExt;
    fs::DirBuilder::new().mode(0o700).create(&dir)?;
    let result = run(&dir, apply);
    let _ = fs::remove_dir_all(dir);
    result
}

pub(super) async fn monitor(base: PathBuf) {
    tokio::time::sleep(Duration::from_secs(90)).await;
    loop {
        let path = base.clone();
        if let Ok(Ok(Some(v))) = tokio::task::spawn_blocking(move || check(&path, false)).await {
            eprintln!("发现 TapMyAgent {v}，运行 tapmyagent update 升级");
            let _=tokio::process::Command::new("/usr/bin/osascript").arg("-e").arg(format!(r#"display notification "发现 {v}，运行 tapmyagent update 升级" with title "TapMyAgent""#)).status().await;
        }
        tokio::time::sleep(Duration::from_secs(86400)).await;
    }
}

pub(super) async fn ensure_idle(c: &Config) -> Result<()> {
    let desktop = c.desktop();
    if desktop.running() && c.state.join("agy-enabled").exists() {
        let catalog = desktop.catalog()?;
        ensure!(
            !catalog["threads"]
                .as_array()
                .context("AGY 状态未知")?
                .iter()
                .any(|t| t["status"]["type"] == "active"),
            "AGY 任务进行中，请稍后升级"
        );
    }
    if c.shared.join("server.sock").exists() {
        tokio::time::timeout(Duration::from_secs(15), codex_idle(&c.shared))
            .await
            .context("Codex 状态检查超时")??;
    }
    Ok(())
}

async fn codex_idle(shared: &Path) -> Result<()> {
    use futures_util::{SinkExt, StreamExt};
    use tokio_tungstenite::tungstenite::Message;
    let mut socket = crate::codex::connect(shared).await?;
    let mut cursor = Value::Null;
    for id in 1..=500 {
        let q = if id == 1 {
            json!({"id":id,"method":"initialize","params":{"clientInfo":{"name":"tapmyagent_update","version":CURRENT}}})
        } else {
            json!({"id":id,"method":"thread/list","params":{"limit":100,"archived":false,"cursor":cursor}})
        };
        socket.send(Message::Text(q.to_string())).await?;
        let result = loop {
            let msg = socket.next().await.context("Codex 已断开")??;
            if !msg.is_text() {
                continue;
            }
            let reply: Value = serde_json::from_str(msg.to_text()?)?;
            if reply["id"] == id && reply["method"].is_null() {
                break reply.get("result").context("Codex 状态未知")?.clone();
            }
        };
        if id == 1 {
            socket
                .send(Message::Text(
                    json!({"method":"initialized","params":{}}).to_string(),
                ))
                .await?;
            continue;
        }
        for t in result["data"].as_array().context("Codex 列表无效")? {
            ensure!(
                t["status"]["type"].as_str().context("Codex 任务状态未知")? != "active",
                "Codex 任务进行中，请稍后升级"
            );
        }
        cursor = result["nextCursor"].clone();
        if cursor.is_null() || cursor == "" {
            return Ok(());
        }
    }
    bail!("Codex 任务过多，无法确认空闲")
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn signed_payload() -> Result<()> {
        for valid in [true, false] {
            let dir = install::temporary(&env::temp_dir());
            fs::create_dir(&dir)?;
            let payload = if valid {
                r#"{"test":true}"#
            } else {
                r#"{"test":false}"#
            };
            let result = verify(
                &dir,
                &json!({"payload":STANDARD.encode(payload),"signature":include_str!("../../../tests/update-fixture.sig")}),
            );
            fs::remove_dir_all(dir)?;
            assert_eq!(result.is_ok(), valid);
        }
        Ok(())
    }

    #[test]
    fn release_order() {
        assert_eq!(version("0.2.0-rc.3").unwrap(), 200003);
        assert_eq!(version("0.2.0").unwrap(), 200099);
        assert!(version("1.2.3-rc.99").is_err());
        assert!(version("../test").is_err());
    }
}
