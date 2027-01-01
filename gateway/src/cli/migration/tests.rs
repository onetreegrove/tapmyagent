use super::*;
use crate::cli::tests::{Fixture, test_identity};
use std::os::unix::fs::symlink;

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

fn legacy(f: &Fixture) -> Result<Config> {
    let mut c = f.config()?;
    private_dir(&c.app)?;
    private_dir(&c.app.join("src"))?;
    for file in ["gateway.ts", "sidecar.ts", "agy-hook.ts"] {
        create(&c.app.join("src").join(file), b"ts")?;
    }
    let mut cfg: Value = serde_json::from_str(DEFAULTS)?;
    cfg["bun"] = json!("~/.bun/bin/bun");
    cfg["node"] = json!("~/.volta/bin/node");
    cfg["port"] = json!(9173);
    cfg["host"] = json!("example.invalid");
    create(&c.app.join("config.json"), &serde_json::to_vec(&cfg)?)?;
    create(&c.app.join("config.local.json"), br#"{"host":"127.0.0.1"}"#)?;
    c.port = 9173;
    create(
        &c.bin,
        b"#!/usr/bin/env python3.13\nlabel='com.tapmyagent.server'\n",
    )?;
    fs::set_permissions(&c.bin, fs::Permissions::from_mode(0o700))?;
    fs::create_dir_all(c.link().parent().unwrap())?;
    symlink(&c.bin, c.link())?;
    let mut plist = vec![];
    c.legacy_plist(&Legacy::read(&c)?)?
        .to_writer_xml(&mut plist)?;
    create(&c.manual(), &plist)?;
    Ok(c)
}

#[cfg(target_os = "macos")]
#[tokio::test]
async fn migration_round_trip() -> Result<()> {
    // Run the installed test executable with the regular path guard and fake launchctl.
    if let Some(action) = env::var_os("TMA_TEST_MIGRATION") {
        let root = home()?;
        ensure!(root.starts_with(env::temp_dir()) && root.join(".fixture-only").is_file());
        let action = action.into_string().unwrap();
        let args = match action.as_str() {
            "check" => vec!["migrate".to_string(), "--check".to_string()],
            "migrate" | "rust-backout" | "devices" | "agy-stats" | "agy-pending" => vec![action],
            _ => bail!("unknown test action"),
        };
        return run(&args).await;
    }
    let f = Fixture::new()?;
    let c = legacy(&f)?;
    test_identity(&c)?;
    create(&c.home.join(".fixture-only"), b"")?;
    let invoke = |exe: &Path, action: &str| -> Result<String> {
        let out = Command::new(exe)
            .args([
                "--exact",
                "cli::migration::tests::migration_round_trip",
                "--nocapture",
            ])
            .env("HOME", &c.home)
            .env("TMA_TEST_MIGRATION", action)
            .output()?;
        let stdout = String::from_utf8(out.stdout)?;
        ensure!(
            out.status.success() && stdout.contains("1 passed"),
            "{stdout} {}",
            String::from_utf8_lossy(&out.stderr)
        );
        Ok(stdout)
    };
    let db = c.state.join("devices.sqlite");
    create(&db, b"")?;
    let mut reg = Registry::open(&db)?;
    let code = reg.issue("viewer")?;
    let viewer = reg.claim(&code)?;
    let token = viewer["token"].as_str().unwrap();
    Connection::open(&db)?.execute_batch("CREATE TABLE agy_delivery(device,client,thread,project,revision,step,digest,status,PRIMARY KEY(device,client));
        INSERT INTO agy_delivery VALUES('d','one','t','p','r',1,'h','unknown'),('d','two','t2','p','r',2,'h','submitted');
        CREATE TABLE agy_request(device,client,model,created,failure,PRIMARY KEY(device,client));
        INSERT INTO agy_request VALUES('d','one','m',100,NULL)")?;
    let snapshot = || -> Result<_> {
        [
            c.app.join("config.json"),
            c.app.join("config.local.json"),
            c.app.join("mac-public.pem"),
            c.tls.join("tls.pem"),
            c.tls.join("tls.key"),
            db.clone(),
        ]
        .iter()
        .map(|p| Ok((p.metadata()?.ino(), fs::read(p)?)))
        .collect::<Result<Vec<_>>>()
    };
    let before = snapshot()?;
    let python = fs::read(&c.bin)?;
    let plist = fs::read(c.manual())?;
    let backup = c.app.join(".legacy-install.json");
    let marker = c.app.join(".rust-install");
    let exe = env::current_exe()?;
    let report = invoke(&exe, "check")?;
    assert!(
        report.contains("设备 1 台") && report.contains("回执 2 条") && !report.contains(token)
    );
    assert!(!backup.exists() && !marker.exists());
    assert_eq!(fs::read(&c.bin)?, python);
    assert_eq!(fs::read(c.manual())?, plist);
    assert!(snapshot()? == before);
    invoke(&exe, "migrate")?;
    private(&backup, false)?;
    assert!(c.owned(&c.manual())?);
    assert!(snapshot()? == before);
    assert!(invoke(&c.bin, "agy-pending")?.contains("submitted"));
    assert!(reg.authorized(token, "/gateway")? && !reg.authorized(token, "/engines/codex")?);
    reg.revoke(viewer["id"].as_str().unwrap())?;
    let code = reg.issue("operator")?;
    let new = reg.claim(&code)?;
    c.receipts(Some(("d", "one", "confirmed")))?;
    let latest = snapshot()?;
    invoke(&c.bin, "rust-backout")?;
    assert!(!backup.exists() && !marker.exists());
    assert_eq!(fs::read(&c.bin)?, python);
    assert_eq!(fs::read(c.manual())?, plist);
    assert!(snapshot()? == latest);
    let reg = Registry::open(&db)?;
    assert!(!reg.authorized(token, "/gateway")?);
    assert!(reg.authorized(new["token"].as_str().unwrap(), "/engines/codex")?);
    assert_eq!(c.receipt_stats()?[0]["status"], "confirmed");
    Ok(())
}

#[test]
fn managed_extensions_and_launch_agents_restore_only_owned_entries() -> Result<()> {
    let f = Fixture::new()?;
    let c = legacy(&f)?;
    let candidate = f.exe("Rust")?;
    let python = fs::read(&c.bin)?;
    let plist = fs::read(c.manual())?;
    private_dir(c.auto().parent().unwrap())?;
    create(&c.auto(), &plist)?;
    let cfg = c.base.join("config");
    let folder = cfg.join("sidecars").join(SIDECAR);
    private_dir(&folder)?;
    let spec = folder.join("sidecar.json");
    let bun = c.home.join(".bun/bin/bun");
    let original = serde_json::to_vec(
        &json!({"display_name":"TapMyAgent · 桌面续聊","command":bun,
        "args":["--no-env-file",c.app.join("src/sidecar.ts")],"restart_policy":"never"}),
    )?;
    create(&spec, &original)?;
    create(&c.state.join("agy-enabled"), b"")?;
    create(&c.state.join("agy-hooks-enabled"), b"")?;
    let hooks = cfg.join("hooks.json");
    let old = hook_spec(format!(
        "{} --no-env-file '{}'",
        bun.display(),
        c.app.join("src/agy-hook.ts").display()
    ));
    let mut settings = json!({"other":1,HOOKS:old});
    create(&hooks, &serde_json::to_vec(&settings)?)?;
    assert!(c.plan(Some(&candidate)).is_err());
    fs::write(
        cfg.join("config.json"),
        serde_json::to_vec(&json!({"sidecars":{SIDECAR:{"enabled":true}}}))?,
    )?;
    fs::write(&spec, b"{}")?;
    assert!(c.plan(Some(&candidate)).is_err());
    fs::write(&spec, &original)?;
    commit(c.plan(Some(&candidate))?)?;
    assert!(c.owned(&c.auto())? && c.owned(&c.manual())?);
    assert_eq!(
        serde_json::from_slice::<Value>(&fs::read(&spec)?)?,
        c.sidecar_spec()
    );
    let rust_hooks = c.rust_hooks()?;
    assert_eq!(
        serde_json::from_slice::<Value>(&fs::read(&hooks)?)?[HOOKS],
        rust_hooks
    );
    settings[HOOKS] = json!({"foreign":true});
    fs::write(&hooks, serde_json::to_vec(&settings)?)?;
    assert!(c.plan(None).is_err());
    assert_eq!(fs::read(&c.bin)?, fs::read(&candidate)?);
    settings[HOOKS] = rust_hooks;
    settings["other"] = json!(2);
    fs::write(&hooks, serde_json::to_vec(&settings)?)?;
    commit(c.plan(None)?)?;
    settings[HOOKS] = old;
    assert_eq!(
        serde_json::from_slice::<Value>(&fs::read(hooks)?)?,
        settings
    );
    assert_eq!(fs::read(spec)?, original);
    assert_eq!(fs::read(c.manual())?, plist);
    assert_eq!(fs::read(c.auto())?, plist);
    assert_eq!(fs::read(&c.bin)?, python);
    Ok(())
}

#[cfg(target_os = "macos")]
#[test]
fn migration_refuses_conflicts_before_writing() -> Result<()> {
    let f = Fixture::new()?;
    let mut c = legacy(&f)?;
    test_identity(&c)?;
    c.host = "example.invalid".into();
    assert!(c.check_migration_certificate().is_err());
    c.host = "127.0.0.1".into();
    let candidate = f.exe("Rust")?;
    let before = fs::read(&c.bin)?;
    let migrate = || c.migrate(&candidate, false);
    let db = c.state.join("devices.sqlite");
    c.migrate(&candidate, true)?;
    assert!(!db.exists());
    let connected = c.state.join("agy-connected");
    create(&connected, b"")?;
    assert!(migrate().is_err());
    fs::remove_file(connected)?;
    let lock = c.switch_lock()?;
    assert!(migrate().is_err());
    drop(lock);
    let pin = c.app.join("mac-public.pem");
    let cert = fs::read(&pin)?;
    fs::write(&pin, b"bad pin")?;
    assert!(migrate().is_err());
    fs::write(pin, cert)?;
    let plist = fs::read(c.manual())?;
    fs::write(c.manual(), b"foreign")?;
    assert!(migrate().is_err());
    fs::write(c.manual(), plist)?;
    fs::remove_file(c.link())?;
    symlink(&candidate, c.link())?;
    assert!(migrate().is_err());
    fs::remove_file(c.link())?;
    symlink(&c.bin, c.link())?;
    let other = c.state.join("other.sqlite");
    create(&other, b"")?;
    Registry::open(&other)?;
    symlink(&other, &db)?;
    assert!(migrate().is_err());
    fs::remove_file(&db)?;
    fs::rename(other, &db)?;
    c.receipts(None)?;
    let conn = Connection::open(&db)?;
    conn.execute_batch("CREATE TABLE agy_delivery(device,client,thread,status)")?;
    assert!(migrate().is_err());
    conn.execute_batch("DROP TABLE agy_delivery; CREATE TABLE agy_delivery(device,client,thread,project,revision,step,digest,status,PRIMARY KEY(device,client));
        INSERT INTO agy_delivery VALUES('d','x','t','p','r',1,'h','unknown'),('d','y','t','p','r',1,'h','sending')")?;
    assert!(migrate().is_err());
    assert!(!c.app.join(".legacy-install.json").exists() && !c.app.join(".rust-install").exists());
    assert_eq!(fs::read(&c.bin)?, before);
    conn.execute_batch("DELETE FROM agy_delivery WHERE client='x'")?;
    migrate()?;
    assert!(migrate().is_err());
    let backup = c.app.join(".legacy-install.json");
    let original = fs::read(&backup)?;
    let mut tampered: Value = serde_json::from_slice(&original)?;
    tampered["manual"] = json!(hex::encode(c.plist_bytes()?));
    fs::write(&backup, serde_json::to_vec(&tampered)?)?;
    assert!(c.backout().is_err());
    assert!(c.owned(&c.manual())?);
    fs::write(backup, original)?;
    let marker = c.app.join(".rust-install");
    fs::write(&marker, b"changed")?;
    assert!(c.backout().is_err());
    assert_eq!(fs::read(&c.bin)?, fs::read(&candidate)?);
    fs::write(marker, b"1\n")?;
    c.backout()?;
    assert_eq!(fs::read(&c.bin)?, before);
    Ok(())
}
