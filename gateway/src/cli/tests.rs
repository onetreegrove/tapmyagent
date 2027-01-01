const PIN: &[u8] = b"isolated-test-pin";
use super::*;
use std::os::unix::fs::symlink;

pub(super) struct Fixture(PathBuf);
impl Fixture {
    pub(super) fn new() -> Result<Self> {
        let path = install::temporary(&env::temp_dir());
        private_dir(&path)?;
        Ok(Self(path))
    }
    pub(super) fn config(&self) -> Result<Config> {
        let c = Config::parse(self.0.clone(), None)?;
        private_dir(&c.state)?;
        private_dir(&c.base.join("config"))?;
        create(
            &c.base.join("config/config.json"),
            br#"{"sidecars":{"other":{"enabled":true}}}"#,
        )?;
        Ok(c)
    }
    pub(super) fn exe(&self, name: &str) -> Result<PathBuf> {
        let f = self.0.join(name);
        create(
            &f,
            format!("#!/bin/sh\necho 'tapmyagent {name}'\n").as_bytes(),
        )?;
        fs::set_permissions(&f, fs::Permissions::from_mode(0o700))?;
        Ok(f)
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn parse_preserves_version_guard_and_validates_overrides() -> Result<()> {
    let fixture = Fixture::new()?;
    let home = &fixture.0;
    let parsed=Config::parse(home.clone(),Some(br#"{"host":"localhost","port":12,"desktopVersion":"other","shared":"~/abc","engines":[]}"#))?;
    assert_eq!(parsed.version, Config::parse(home.clone(), None)?.version);
    assert_eq!(parsed.engines, Some(vec![]));
    assert_eq!(parsed.shared, home.join("abc"));
    assert_eq!(parsed.tls, parsed.shared);
    assert_eq!(parsed.port, 12);
    for raw in [
        r#"{"engines":["../test"]}"#,
        r#"{"port":65536}"#,
        r#"{"host":"wss://example.org"}"#,
        r#"{"shared":"foo"}"#,
        r#"{"engines":null}"#,
    ] {
        assert!(Config::parse(home.clone(), Some(raw.as_bytes())).is_err());
    }
    Ok(())
}
#[test]
fn setup_requires_explicit_identity_and_never_uses_a_bundled_pin() -> Result<()> {
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    assert!(c.pin().is_err());
    assert!(
        c.setup(&fixture.exe("candidate")?, br#"{"host":"localhost"}"#)
            .is_err()
    );
    assert!(!c.app.exists());
    assert!(!c.tls.exists());
    Ok(())
}

#[test]
fn setup_upgrade_and_rollback_preserve_state_and_reject_clobber() -> Result<()> {
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    let (first, next) = (fixture.exe("first")?, fixture.exe("next")?);
    let cfg = br#"{"host":"localhost"}"#;
    create(&c.state.join("devices.sqlite"), b"unchanged")?;
    c.place(&first, Some(cfg), PIN)?;
    assert!(!c.auto().exists() && !c.manual().exists());
    assert_eq!(fs::read_link(c.home.join(".local/bin/tapmyagent"))?, c.bin);
    assert!(c.place(&next, None, PIN).is_err());
    assert_eq!(fs::read(&c.bin)?, fs::read(&first)?);
    c.update(Some(&next))?;
    assert_eq!(fs::read(&c.bin)?, fs::read(&next)?);
    let bad = fixture.exe("bad")?;
    fs::write(&bad, b"#!/bin/sh\nexit 1\n")?;
    assert!(c.update(Some(&bad)).is_err());
    assert_eq!(fs::read(&c.bin)?, fs::read(&next)?);
    c.update(None)?;
    assert_eq!(fs::read(&c.bin)?, fs::read(first)?);
    assert_eq!(fs::read(c.database()?)?, b"unchanged");
    assert_eq!(fs::read(c.app.join("config.local.json"))?, cfg);
    assert_eq!(c.pin()?, PIN);
    Ok(())
}
#[test]
fn launchd_owns_only_expected_plists() -> Result<()> {
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    let path = c.manual();
    assert!(!c.owned(&path)?);
    create(&path, &c.plist_bytes()?)?;
    assert!(c.owned(&path)?);
    let mut p = plist::Value::from_file(&path)?;
    let d = p.as_dictionary_mut().unwrap();
    assert_eq!(
        d["ProgramArguments"].as_array().unwrap()[1].as_string(),
        Some("serve")
    );
    d.insert(
        "Label".to_string(),
        plist::Value::String("foreign".to_string()),
    );
    p.to_file_xml(&path)?;
    assert!(c.owned(&path).is_err());
    fs::remove_file(&path)?;
    symlink("does-not-exist", &path)?;
    assert!(c.owned(&path).is_err());
    Ok(())
}
#[test]
fn sidecar_and_hooks_are_reversible_and_preserve_unrelated_settings() -> Result<()> {
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    let cfg = c.base.join("config/config.json");
    let hooks = c.base.join("config/hooks.json");
    create(&hooks, br#"{"other":{"enabled":false}}"#)?;
    assert!(c.hooks(true).is_err());
    for _ in 0..2 {
        c.mode(true)?;
        c.hooks(true)?;
    }
    let mut data: Value = serde_json::from_slice(&fs::read(&cfg)?)?;
    assert_eq!(data["sidecars"]["tapmyagent-continuation"]["enabled"], true);
    data["unrelated"] = json!(12);
    fs::write(&cfg, serde_json::to_vec(&data)?)?;
    let live: Value = serde_json::from_slice(&fs::read(&hooks)?)?;
    assert_eq!(
        live["tapmyagent-desktop-live"].as_object().unwrap().len(),
        6
    );
    assert!(
        live["tapmyagent-desktop-live"]["PreToolUse"][0]["hooks"][0]["command"]
            .as_str()
            .unwrap()
            .ends_with(" agy-hook")
    );
    c.mode(false)?;
    assert_eq!(
        serde_json::from_slice::<Value>(&fs::read(&cfg)?)?,
        json!({"sidecars":{"other":{"enabled":true}},"unrelated":12})
    );
    assert_eq!(
        serde_json::from_slice::<Value>(&fs::read(&hooks)?)?,
        json!({"other":{"enabled":false}})
    );
    assert!(!c.state.join("agy-enabled").exists() && !c.state.join("agy-hooks-enabled").exists());
    Ok(())
}
#[test]
fn reject_conflicting_agy_settings_and_symlink() -> Result<()> {
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    let cfg = c.base.join("config/config.json");
    let hooks = c.base.join("config/hooks.json");
    c.mode(true)?;
    let original = br#"{"tapmyagent-desktop-live":{"enabled":false}}"#;
    create(&hooks, original)?;
    assert!(c.hooks(true).is_err());
    assert_eq!(fs::read(&hooks)?, original);
    fs::remove_file(&hooks)?;
    symlink(&cfg, &hooks)?;
    assert!(c.hooks(true).is_err());
    fs::remove_file(&hooks)?;
    let spec = c
        .base
        .join("config/sidecars/tapmyagent-continuation/sidecar.json");
    fs::write(&spec, b"{}")?;
    assert!(c.mode(false).is_err());
    assert_eq!(fs::read(spec)?, b"{}");
    Ok(())
}
#[test]
fn receipt_resolution_is_atomic_and_never_replays() -> Result<()> {
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    create(&c.state.join("devices.sqlite"), b"")?;
    let db = Connection::open(c.database()?)?;
    db.execute_batch("CREATE TABLE agy_delivery(device,client,thread,status);
        INSERT INTO agy_delivery VALUES('d1','a','one','unknown'),('d2','a','two','sending'),('d1','b','one','submitted')")?;
    c.receipts(None)?;
    db.execute_batch(
        "ALTER TABLE agy_delivery ADD COLUMN project;
        ALTER TABLE agy_delivery ADD COLUMN revision;
        ALTER TABLE agy_delivery ADD COLUMN step;
        ALTER TABLE agy_delivery ADD COLUMN digest;",
    )?;
    assert_eq!(c.receipt_stats()?[0]["dated"], 0);
    db.execute_batch(
        "CREATE TABLE agy_request(device,client,created,failure,model);
        INSERT INTO agy_request VALUES('d1','a',unixepoch(),'desktop_read',NULL)",
    )?;
    c.receipts(None)?;
    let stats = c.receipt_stats()?;
    assert_eq!(stats[2]["dated"], 1);
    assert!(stats[2]["payloadBytes"].as_u64().unwrap() > 0);
    assert!(!stats.to_string().contains("desktop_read"));
    c.receipts(Some(("d2", "a", "confirmed")))?;
    assert_eq!(
        db.query_row(
            "SELECT status FROM agy_delivery WHERE device='d1' AND client='a'",
            [],
            |r| r.get::<_, String>(0)
        )?,
        "unknown"
    );
    assert!(c.receipts(Some(("d2", "a", "cancelled"))).is_err());
    assert!(c.receipts(Some(("missing", "a", "cancelled"))).is_err());
    assert!(c.receipts(Some(("d1", "b", "other"))).is_err());
    c.receipts(Some(("d1", "b", "confirmed")))?;
    assert!(c.receipts(Some(("d1", "b", "cancelled"))).is_err());
    assert_eq!(
        db.query_row(
            "SELECT count(*) FROM agy_delivery WHERE status IN ('unknown','sending','confirmed')",
            [],
            |row| row.get::<_, i64>(0)
        )?,
        3
    );
    Ok(())
}

pub(super) fn test_identity(c: &Config) -> Result<()> {
    private_dir(&c.tls)?;
    private_dir(&c.app)?;
    create(&c.tls.join("cert.cnf"),b"[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=ext\n[dn]\nCN=localhost\n[ext]\nsubjectAltName=IP:127.0.0.1\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n")?;
    let out = Command::new("/usr/bin/openssl")
        .current_dir(&c.tls)
        .args([
            "req", "-config", "cert.cnf", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            "-keyout", "tls.key", "-out", "tls.pem",
        ])
        .output()?;
    ensure!(out.status.success(), "临时证书生成失败");
    for file in ["tls.pem", "tls.key"] {
        fs::set_permissions(c.tls.join(file), fs::Permissions::from_mode(0o600))?;
    }
    let pin = c.app.join("mac-public.pem");
    create(&pin, &fs::read(c.tls.join("tls.pem"))?)?;
    c.check_certificate()?;
    Ok(())
}

// No launchd, real credentials or production engines. Bind only loopback.
// This also verifies a self-signed CA:FALSE server cert as used on the Mac.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn production_probe_validates_tls_and_anonymous_rejection() -> Result<()> {
    let fixture = Fixture::new()?;
    let mut c = fixture.config()?;
    c.host = "127.0.0.1".into();
    c.port = std::net::TcpListener::bind(("127.0.0.1", 0))?
        .local_addr()?
        .port();
    test_identity(&c)?;
    let pin = c.app.join("mac-public.pem");
    let db = c.state.join("devices.sqlite");
    create(&db, b"")?;
    let task = tokio::spawn(crate::gateway::production(
        c.desktop(),
        c.shared.clone(),
        c.tls.clone(),
        c.host.clone(),
        c.port,
        Some(vec![]),
    ));
    let mut result = Ok(());
    for _ in 0..25 {
        tokio::time::sleep(Duration::from_millis(20)).await;
        result = tokio::time::timeout(Duration::from_secs(2), c.probe()).await?;
        if result.is_ok() || task.is_finished() {
            break;
        }
    }
    if task.is_finished() {
        task.await??;
        bail!("网关提前退出");
    }
    result?;
    fs::write(&pin, PIN)?;
    assert!(c.check_certificate().is_err());
    assert!(
        tokio::time::timeout(Duration::from_secs(2), c.probe())
            .await?
            .is_err()
    );
    task.abort();
    let _ = task.await;
    Ok(())
}

#[tokio::test]
async fn isolated_stop_and_uninstall() -> Result<()> {
    // Execute the installed test copy so the normal installed-path guard stays active.
    // The test-only launchctl implementation reports a stopped job and rejects writes.
    if let Some(action) = env::var_os("TMA_FIXTURE_ACTION") {
        let root = home()?;
        ensure!(root.starts_with(env::temp_dir()) && root.join(".fixture-only").is_file());
        let action = action.into_string().unwrap();
        ensure!(matches!(action.as_str(), "stop" | "uninstall"));
        return run(&[action]).await;
    }
    let fixture = Fixture::new()?;
    let c = fixture.config()?;
    create(&c.home.join(".fixture-only"), b"")?;
    c.place(&env::current_exe()?, None, PIN)?;
    create(&c.manual(), &c.plist_bytes()?)?;
    let db = c.state.join("devices.sqlite");
    create(&db, b"")?;
    let mut reg = Registry::open(&db)?;
    let code = reg.issue("viewer")?;
    let device = reg.claim(&code)?;
    let token = device["token"].as_str().unwrap();
    for action in ["stop", "uninstall", "uninstall"] {
        let pending = reg.issue("viewer")?;
        let result = Command::new(&c.bin)
            .args(["--exact", "cli::tests::isolated_stop_and_uninstall"])
            .env("HOME", &c.home)
            .env("TMA_FIXTURE_ACTION", action)
            .output()?;
        ensure!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stdout)
        );
        assert!(!reg.authorized(&pending, "/pair")?);
        assert_eq!(reg.authorized(token, "/gateway")?, action == "stop");
        assert_eq!(c.manual().exists(), action == "stop");
        assert!(c.bin.exists() && c.app.join(".rust-install").exists());
    }
    Ok(())
}

#[cfg(target_os = "macos")]
#[test]
fn signed_pkg_rejects_tampering_and_supports_rollback() -> Result<()> {
    use crate::feed;
    use base64::{Engine as _, engine::general_purpose::STANDARD};
    let f = Fixture::new()?;
    let dir = &f.0;
    let root = dir.join("root");
    let dist = dir.join("dist");
    fs::create_dir(&root)?;
    fs::create_dir(&dist)?;
    let next = f.exe("0.2.0-rc.5")?;
    fs::copy(&next, root.join("tapmyagent"))?;
    let name = "TapMyAgent-Mac-0.2.0-rc.5-arm64.pkg";
    ensure!(
        Command::new("/usr/bin/pkgbuild")
            .arg("--root")
            .arg(&root)
            .args([
                "--identifier",
                "com.tapmyagent.test",
                "--version",
                "1",
                "--install-location",
                "/"
            ])
            .arg(dist.join(name))
            .output()?
            .status
            .success()
    );
    // Both architecture entries are required by the publisher. No real
    // service or launchctl is touched by this fixture.
    fs::copy(
        dist.join(name),
        dist.join("TapMyAgent-Mac-0.2.0-rc.5-x86_64.pkg"),
    )?;
    create(
        &dir.join("sign.py"),
        include_bytes!("../../../updates/sign.py"),
    )?;
    create(&dir.join("notes"), b"QA")?;
    let key = dir.join("test.key");
    ensure!(
        Command::new("openssl")
            .args(["genrsa", "-out"])
            .arg(&key)
            .arg("2048")
            .output()?
            .status
            .success()
    );
    fs::set_permissions(&key, fs::Permissions::from_mode(0o600))?;
    let public = Command::new("openssl")
        .args(["rsa", "-in"])
        .arg(&key)
        .args(["-RSAPublicKey_out", "-outform", "DER"])
        .output()?;
    ensure!(public.status.success());
    let pin = STANDARD.encode(public.stdout);
    create(&dir.join("public.b64"), pin.as_bytes())?;
    let tag = "tauri-gateway-v0.2.0-rc.5";
    ensure!(
        Command::new("python3")
            .current_dir(dir)
            .args([
                "sign.py", tag, "dist", "--notes", "notes", "--key", "test.key"
            ])
            .status()?
            .success()
    );
    let list = json!([{"tag_name":tag,"draft":false,"prerelease":true,"assets":[{"name":"update.json"},{"name":name}]}]);
    let release = feed::latest(
        &serde_json::to_vec(&list)?,
        "0.2.0-rc.4",
        feed::Target::Mac("arm64"),
    )
    .map_err(anyhow::Error::msg)?
    .context("missing release")?;
    let offer = release
        .verify_fixture(&fs::read(dist.join("update.json"))?, &pin)
        .map_err(anyhow::Error::msg)?;
    let pkg = dir.join("update.pkg");
    fs::write(&pkg, b"changed")?;
    ensure!(updates::candidate(dir, &offer).is_err() && !dir.join("expanded").exists());
    fs::copy(dist.join(name), &pkg)?;
    let binary = updates::candidate(dir, &offer)?;
    let c = f.config()?;
    let original = f.exe("0.2.0-rc.4")?;
    c.place(&original, Some(br#"{"host":"localhost"}"#), PIN)?;
    c.update(Some(&binary))?;
    assert_eq!(fs::read(&c.bin)?, fs::read(next)?);
    c.update(None)?;
    assert_eq!(fs::read(c.bin)?, fs::read(original)?);
    Ok(())
}

#[cfg(target_os = "macos")]
#[test]
fn pkg_source_allows_system_ownership_only_for_executables() -> Result<()> {
    let f = Fixture::new()?;
    let system = Path::new("/usr/bin/true");
    assert_eq!(install::open_binary(system)?.metadata()?.uid(), 0);
    assert!(load(system).is_err());
    let binary = f.exe("candidate")?;
    let link = f.0.join("link");
    symlink(&binary, &link)?;
    assert!(install::open_binary(&link).is_err());
    for mode in [0o600, 0o777] {
        fs::set_permissions(&binary, fs::Permissions::from_mode(mode))?;
        assert!(install::open_binary(&binary).is_err());
    }
    Ok(())
}
