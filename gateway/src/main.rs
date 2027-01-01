mod activity;
mod agy;
mod cli;
mod codex;
mod desktop;
mod engines;
mod feed {
    include!("../../updates/feed.rs");
}
mod gateway;
mod hook;
mod registry;
use anyhow::{Result, bail, ensure};
use registry::Registry;
use std::{os::unix::fs::MetadataExt, path::Path};

fn private(path: &Path, dir: bool) -> Result<()> {
    let m = path.symlink_metadata()?;
    ensure!(
        m.uid() == unsafe { libc::getuid() }
            && m.mode() & 0o077 == 0
            && if dir { m.is_dir() } else { m.is_file() },
        "本机文件权限错误"
    );
    Ok(())
}

#[tokio::main(worker_threads = 2)]
async fn main() -> Result<()> {
    unsafe {
        libc::umask(0o077);
    }
    let args: Vec<_> = std::env::args().skip(1).collect();
    if args.first().is_none_or(|a| a != "--isolated") {
        return cli::run(&args).await;
    }
    ensure!(cfg!(debug_assertions), "隔离测试只允许调试构建");
    let Some((state, commands)) = args[1..].split_first() else {
        bail!("tapmyagent STATE_DIR <init|pair|devices|revoke|serve>")
    };
    let dir = Path::new(state);
    if let [command, base] = commands
        && command == "agy-hook"
    {
        hook::run(dir, Path::new(base)).await;
        return Ok(());
    }
    private(dir, true)?;
    let db = dir.join("devices.sqlite");
    let cmd = commands.iter().map(String::as_str).collect::<Vec<_>>();
    if db.try_exists()? {
        private(&db, false)?
    } else {
        ensure!(cmd == ["init"], "请先初始化隔离目录")
    }
    let mut reg = Registry::open(&db)?;
    match cmd.as_slice() {
        ["init"] => {}
        ["pair"] => println!("{}", reg.issue("operator")?),
        ["pair", "--read-only"] => println!("{}", reg.issue("viewer")?),
        ["devices"] => println!("{}", serde_json::to_string(&reg.devices()?)?),
        ["revoke", id] => reg.revoke(id)?,
        ["serve", tls, shared, base, plist, version, mode] => {
            ensure!(matches!(*mode, "synthetic" | "desktop"));
            let simulated = *mode == "synthetic";
            if simulated {
                ensure!(dir == Path::new(base));
            }
            let desktop = desktop::Desktop {
                base: Path::new(base).canonicalize()?,
                state: dir.into(),
                plist: plist.into(),
                version: version.to_string(),
                simulated,
            };
            if simulated {
                desktop.catalog()?;
            }
            gateway::isolated(desktop, shared.into(), tls.into()).await?
        }
        _ => bail!("无效命令"),
    }
    Ok(())
}
