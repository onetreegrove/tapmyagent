use super::*;
use crate::feed;
use std::os::unix::fs::DirBuilderExt;

const CURRENT: &str = env!("CARGO_PKG_VERSION");
const INSTALL: &str = include_str!("../../upgrade-local.sh");

fn download(url: &str, file: &Path, limit: usize) -> Result<()> {
    let status = Command::new("/usr/bin/curl")
        .args([
            "-q",
            "-fsSL",
            "--proto",
            "=https",
            "--proto-redir",
            "=https",
            "--max-redirs",
            "5",
            "--connect-timeout",
            "10",
            "--max-time",
            "120",
            "--max-filesize",
            &limit.to_string(),
            "-o",
        ])
        .arg(file)
        .arg(url)
        .status()?;
    ensure!(
        status.success() && file.metadata()?.len() <= limit as u64,
        "无法下载更新，请检查 GitHub 连接或文件大小"
    );
    Ok(())
}

pub(super) fn candidate(dir: &Path, offer: &feed::Offer) -> Result<PathBuf> {
    let pkg = dir.join("update.pkg");
    offer
        .verify_package(fs::File::open(&pkg)?)
        .map_err(anyhow::Error::msg)?;
    let expanded = dir.join("expanded");
    ensure!(
        Command::new("/usr/sbin/pkgutil")
            .arg("--expand-full")
            .arg(pkg)
            .arg(&expanded)
            .status()?
            .success(),
        "无法解开已验证的 PKG"
    );
    let payload = expanded.join("Payload");
    let binary = payload.join("tapmyagent");
    ensure!(
        payload.symlink_metadata()?.is_dir() && binary.symlink_metadata()?.is_file(),
        "网关安装包结构错误"
    );
    let output = Command::new(&binary).arg("--version").output()?;
    ensure!(
        output.status.success()
            && output.stdout == format!("tapmyagent {}\n", offer.release.version).as_bytes(),
        "候选网关版本与清单不符"
    );
    Ok(binary)
}

fn run(dir: &Path, apply: bool) -> Result<()> {
    let arch = match env::consts::ARCH {
        "aarch64" => "arm64",
        "x86_64" => "x86_64",
        _ => bail!("不支持的架构"),
    };
    let list = dir.join("releases.json");
    download(feed::LIST, &list, feed::LIST_LIMIT)?;
    let Some(release) = feed::latest(&fs::read(list)?, CURRENT, feed::Target::Mac(arch))
        .map_err(anyhow::Error::msg)?
    else {
        println!("当前网关 {CURRENT}，最近的发布中没有适用的新版本");
        return Ok(());
    };
    let meta = dir.join("update.json");
    download(&release.manifest_url(), &meta, feed::META_LIMIT)?;
    let offer = release
        .verify(&fs::read(meta)?)
        .map_err(anyhow::Error::msg)?;
    let notes: String = offer
        .notes
        .chars()
        .filter(|c| *c == '\n' || !c.is_control())
        .collect();
    println!(
        "当前网关 {CURRENT}，可更新至 {} ({arch})\n{notes}",
        offer.release.version
    );
    if !apply {
        println!("确认任务空闲后，运行 ~/.local/bin/tapmyagent update 执行升级");
        return Ok(());
    }
    download(
        &offer.package_url(),
        &dir.join("update.pkg"),
        feed::PACKAGE_LIMIT,
    )?;
    let binary = candidate(dir, &offer)?;
    // Reuse the local upgrader's idle check, launch mode and rollback trap.
    ensure!(
        Command::new("/bin/bash")
            .args(["-c", INSTALL, "update"])
            .arg(binary)
            .current_dir(dir)
            .status()?
            .success(),
        "升级未完成，请检查 status 和 doctor"
    );
    Ok(())
}

pub(super) fn check(base: &Path, apply: bool) -> Result<()> {
    let dir = install::temporary(base);
    fs::DirBuilder::new().mode(0o700).create(&dir)?;
    let result = run(&dir, apply);
    let clean = fs::remove_dir_all(&dir);
    result?;
    clean.context("无法清理临时更新目录")
}
