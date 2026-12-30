// Commit the request before asking the sidecar. A restart, a lost response or
// an ambiguous write must never cause a retry against the desktop.
use super::*;
use crate::registry::valid_hex;
use rusqlite::{OptionalExtension, Row, TransactionBehavior, params};

struct Receipt {
    device: String,
    client: String,
    thread: String,
    project: Option<String>,
    revision: Option<String>,
    step: Option<i64>,
    digest: Option<String>,
    status: String,
}
impl Receipt {
    fn read(r: &Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            device: r.get("device")?,
            client: r.get("client")?,
            thread: r.get("thread")?,
            project: r.get("project")?,
            revision: r.get("revision")?,
            step: r.get("step")?,
            digest: r.get("digest")?,
            status: r.get("status")?,
        })
    }
    // Keep the original eight-column table readable by rollback builds.
    fn check_model(&self, db: &Connection, model: Option<&str>) -> Result<()> {
        let saved: Option<Option<String>> = db
            .query_row(
                "SELECT model FROM agy_request WHERE device=? AND client=?",
                params![self.device, self.client],
                |row| row.get(0),
            )
            .optional()?;
        ensure!(
            saved.as_ref().map(|m| m.as_deref()) == Some(model),
            "模型不一致或旧记录缺少模型，请使用 message/receipt 核对"
        );
        Ok(())
    }
    fn failure(&self, db: &Connection, stage: &str) {
        if !matches!(
            db.execute(
                "UPDATE agy_request SET failure=? WHERE device=? AND client=? AND failure IS NOT ?",
                params![stage, self.device, self.client, stage]
            ),
            Ok(0)
        ) {
            eprintln!("AGY 回执异常 {stage}，请用 agy-pending 核对，禁止重发");
        }
    }
    fn update(&self, db: &Connection, status: &str) -> Result<()> {
        if let Err(err) = db.execute("UPDATE agy_delivery SET status=? WHERE device=? AND client=? AND status IN ('sending','submitted','unknown')",params![status,self.device,self.client]) {
            self.failure(db,"receipt_write");
            return Err(err.into());
        }
        Ok(())
    }
    fn matches_desktop(&self, desktop: &Desktop) -> Result<bool> {
        let (Some(project), Some(step), Some(digest)) = (&self.project, self.step, &self.digest)
        else {
            return Ok(false);
        };
        Ok(desktop
            .appended(&self.thread, project, step)?
            .is_some_and(|body| hash(&format!("{}\0{body}", self.client)) == *digest))
    }
    fn apply_evidence(&self, db: &Connection, evidence: Result<bool>) -> Result<()> {
        match evidence {
            Ok(true) => self.update(db, "confirmed")?,
            Err(_) => self.failure(db, "desktop_read"),
            Ok(false) => {}
        }
        Ok(())
    }
    fn reconcile(&self, db: &Connection, desktop: &Desktop) -> Result<String> {
        if !matches!(self.status.as_str(), "sending" | "submitted" | "unknown") {
            return Ok(self.status.clone());
        }
        self.apply_evidence(db, self.matches_desktop(desktop))?;
        Ok(db.query_row(
            "SELECT status FROM agy_delivery WHERE device=? AND client=?",
            params![self.device, self.client],
            |row| row.get(0),
        )?)
    }
}

// No DB guard spans a desktop file read. The conditional UPDATE protects terminal decisions.
fn poll_receipts(
    db: &Mutex<Connection>,
    mut lookup: impl FnMut(&Receipt) -> Result<bool>,
) -> Result<()> {
    let rows = {
        let conn = db.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT * FROM agy_delivery WHERE status IN ('sending','submitted','unknown')",
        )?;
        stmt.query_map([], Receipt::read)?
            .collect::<rusqlite::Result<Vec<_>>>()?
    };
    for row in rows {
        let evidence = lookup(&row);
        if !matches!(evidence, Ok(false)) {
            row.apply_evidence(&db.lock().unwrap(), evidence)?;
        }
    }
    Ok(())
}

pub(super) fn init(db: &Connection) -> Result<()> {
    db.execute_batch(
        "CREATE TABLE IF NOT EXISTS agy_delivery(
            device TEXT,client TEXT,thread TEXT,project TEXT,revision TEXT,step INTEGER,
            digest TEXT,status TEXT,PRIMARY KEY(device,client));
            CREATE TABLE IF NOT EXISTS agy_request(
            device TEXT, client TEXT, model TEXT, created INTEGER NOT NULL, failure TEXT,
            PRIMARY KEY(device,client));
            CREATE TRIGGER IF NOT EXISTS agy_cancel_time AFTER INSERT ON agy_delivery
            WHEN NEW.status='cancelled' BEGIN
                INSERT INTO agy_request(device,client,created) VALUES(NEW.device,NEW.client,unixepoch());
            END;
            CREATE UNIQUE INDEX IF NOT EXISTS agy_inflight ON agy_delivery(thread)
                WHERE status IN ('sending','submitted','unknown');
            UPDATE agy_delivery SET status='unknown' WHERE status='sending';",
    )?;
    Ok(())
}
fn status(s: &str) -> Value {
    json!({"status":s})
}
impl Agy {
    pub(super) fn reconcile_pending(&self) -> Result<()> {
        poll_receipts(&self.0.db, |r| r.matches_desktop(&self.0.desktop))
    }
    pub(super) fn delivery(&self, device: &str, method: &str, p: &Value) -> Result<Value> {
        let client = p["clientId"].as_str().unwrap_or_default();
        let thread = p["threadId"].as_str().unwrap_or_default();
        ensure!(
            client.len() == 36
                && client
                    .bytes()
                    .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f' | b'-'))
                && valid_id(thread),
            "消息标识无效"
        );
        let mut db = self.0.db.lock().unwrap();
        let prior = db
            .query_row(
                "SELECT * FROM agy_delivery WHERE device=? AND client=?",
                params![device, client],
                Receipt::read,
            )
            .optional()?;
        ensure!(
            prior.as_ref().is_none_or(|r| r.thread == thread),
            "消息标识冲突"
        );
        if method == "message/receipt" {
            if let Some(r) = prior {
                return Ok(status(&r.reconcile(&db, &self.0.desktop)?));
            }
            db.execute(
                "INSERT INTO agy_delivery(device,client,thread,status) VALUES(?,?,?,'cancelled')",
                params![device, client, thread],
            )?;
            return Ok(status("cancelled"));
        }
        let text = p["text"].as_str().unwrap_or_default();
        let revision = p["revision"].as_str().unwrap_or_default();
        ensure!(
            method == "message/submit" && valid_message(text) && valid_hex(revision, 64),
            "仅支持 8192 字节以内的文本"
        );
        let model = p.get("model");
        ensure!(
            model.is_none_or(|m| m.as_str().is_some_and(valid_model)),
            "模型格式无效"
        );
        let digest = hash(&format!("{client}\0{text}"));
        if let Some(r) = prior {
            if r.status == "cancelled" {
                return Ok(status("cancelled"));
            }
            ensure!(
                r.digest.as_ref() == Some(&digest) && r.revision.as_deref() == Some(revision),
                "消息标识冲突"
            );
            r.check_model(&db, model.and_then(Value::as_str))?;
            return Ok(status(&r.reconcile(&db, &self.0.desktop)?));
        }
        if model.is_some() && !self.0.bridge.models() {
            return Ok(status("conflict"));
        }
        let pending = db.query_row(
            "SELECT * FROM agy_delivery WHERE thread=? AND status IN ('sending','submitted','unknown')",
            [thread], Receipt::read,
        ).optional()?;
        if let Some(pending) = pending
            && pending.reconcile(&db, &self.0.desktop)? != "confirmed"
        {
            return Ok(status("busy"));
        }
        if !self.online() {
            return Ok(status("offline"));
        }
        let Ok(head) = self.0.desktop.head(thread) else {
            return Ok(status("conflict"));
        };
        if head["revision"] != revision {
            return Ok(status("conflict"));
        }
        let project = head["project"].as_str().context("当前项目不可用")?;
        let step = head["step"].as_i64().context("桌面任务已变化")?;
        let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
        ensure!(
            tx.prepare("SELECT 1 FROM device WHERE id=? AND role='operator'")?
                .exists([device])?,
            "设备已撤销"
        );
        tx.execute(
            "INSERT INTO agy_delivery VALUES(?,?,?,?,?,?,?,'sending')",
            params![device, client, thread, project, revision, step, digest],
        )?;
        tx.execute(
            "INSERT INTO agy_request(device,client,model,created) VALUES(?,?,?,unixepoch())",
            params![device, client, model.and_then(Value::as_str)],
        )?;
        let r = tx.query_row(
            "SELECT * FROM agy_delivery WHERE device=? AND client=?",
            params![device, client],
            Receipt::read,
        )?;
        tx.commit()?;
        drop(db);
        let mut request = json!({"threadId":thread,"revision":revision,"text":text});
        if let Some(model) = model {
            request["model"] = model.clone();
        }
        let this = self.clone();
        let rx = self.0.bridge.submit(&self.0.desktop.state, request);
        tokio::spawn(async move {
            let outcome = match rx {
                None => "conflict".to_string(),
                Some(rx) => tokio::time::timeout(Duration::from_secs(30), rx)
                    .await
                    .ok()
                    .and_then(Result::ok)
                    .unwrap_or_else(|| "unknown".into()),
            };
            if spawn_blocking(move || {
                let db = this.0.db.lock().unwrap();
                if outcome == "unknown" {
                    r.failure(&db, "dispatch_unknown");
                }
                let result = r.update(&db, &outcome);
                drop(db);
                this.invalidate();
                result
            })
            .await
            .is_err()
            {
                eprintln!("AGY 回执任务中断，请用 agy-pending 核对");
            }
        });
        Ok(status("sending"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    // Read the evidence from a designated live probe, then simulate the crash in RAM.
    #[test]
    #[ignore = "requires a previously confirmed desktop probe and local AGY"]
    fn verify_recorded_delivery() -> Result<()> {
        let config=std::process::Command::new("bun").current_dir(env!("CARGO_MANIFEST_DIR"))
            .args(["--no-env-file","-e",r#"
                import { desktopHome, desktopPlist, desktopVersion, stateDirectory } from "../server/src/config.ts";
                console.log(JSON.stringify([desktopHome,desktopPlist,desktopVersion,stateDirectory]));
            "#]).output()?;
        ensure!(config.status.success(), "无法读取桌面配置");
        let [base, plist, version, state]: [String; 4] = serde_json::from_slice(&config.stdout)?;
        let desktop = Desktop {
            base: base.into(),
            plist: plist.into(),
            version,
            state: state.into(),
            simulated: false,
        };
        let source = Connection::open_with_flags(
            desktop.state.join("devices.sqlite"),
            rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
        )?;
        let r = source.query_row(
            "SELECT * FROM agy_delivery WHERE device=? AND client=? AND status='confirmed'",
            params![
                std::env::var("TMA_PROBE_DEVICE")?,
                std::env::var("TMA_PROBE_CLIENT")?
            ],
            Receipt::read,
        )?;
        drop(source);
        let db = Connection::open_in_memory()?;
        init(&db)?;
        db.execute(
            "INSERT INTO agy_delivery VALUES(?,?,?,?,?,?,?,'sending')",
            params![
                r.device, r.client, r.thread, r.project, r.revision, r.step, r.digest
            ],
        )?;
        init(&db)?;
        let pending = db.query_row("SELECT * FROM agy_delivery", [], Receipt::read)?;
        assert_eq!(pending.status, "unknown");
        assert_eq!(pending.reconcile(&db, &desktop)?, "confirmed");
        assert_eq!(
            db.query_row("SELECT status FROM agy_delivery", [], |row| row
                .get::<_, String>(0))?,
            "confirmed"
        );
        Ok(())
    }

    #[test]
    fn slow_desktop_does_not_lock_writers_or_override_manual_decisions() -> Result<()> {
        let db = Mutex::new(Connection::open_in_memory()?);
        {
            let conn = db.lock().unwrap();
            init(&conn)?;
            for n in 0..128 {
                conn.execute("INSERT INTO agy_delivery(device,client,thread,status) VALUES('a',?,?,'unknown')",
                    params![n.to_string(),n.to_string()])?;
            }
        }
        let mut elapsed = Vec::new();
        poll_receipts(&db, |r| {
            std::thread::sleep(Duration::from_millis(1));
            let start = Instant::now();
            let conn = db.try_lock().expect("writer blocked by desktop scan");
            conn.execute(
                "UPDATE agy_delivery SET status='cancelled' WHERE device=? AND client=?",
                params![r.device, r.client],
            )?;
            conn.execute(
                "INSERT INTO agy_delivery(device,client,thread,status) VALUES('b',?,?,'sending')",
                params![r.client, r.thread],
            )?;
            elapsed.push(start.elapsed());
            Ok(true)
        })?;
        elapsed.sort();
        assert_eq!(elapsed.len(), 128);
        println!(
            "128 delayed reads, writer p95 {:?}, max {:?}",
            elapsed[121], elapsed[127]
        );
        let conn = db.lock().unwrap();
        assert_eq!(
            conn.query_row(
                "SELECT count(*) FROM agy_delivery WHERE status='cancelled'",
                [],
                |r| r.get::<_, i64>(0)
            )?,
            128
        );
        Ok(())
    }

    #[test]
    fn locked_database_keeps_reservation_after_restart() -> Result<()> {
        let path = std::env::temp_dir().join(format!("tma-receipt-{}.sqlite", Uuid::new_v4()));
        let db = Connection::open(&path)?;
        db.busy_timeout(Duration::ZERO)?;
        init(&db)?;
        db.execute_batch("INSERT INTO agy_delivery(device,client,thread,status) VALUES('d','c','t','sending');
            INSERT INTO agy_request(device,client,model,created) VALUES('d','c','pro',unixepoch());")?;
        let row = db.query_row("SELECT * FROM agy_delivery", [], Receipt::read)?;
        let lock = Connection::open(&path)?;
        lock.execute_batch("BEGIN IMMEDIATE")?;
        let err = row.update(&db, "submitted").unwrap_err();
        assert_eq!(
            err.downcast_ref::<rusqlite::Error>()
                .and_then(|e| e.sqlite_error_code()),
            Some(rusqlite::ErrorCode::DatabaseBusy)
        );
        lock.execute_batch("ROLLBACK")?;
        drop(lock);
        drop(db);
        let db = Connection::open(&path)?;
        init(&db)?;
        let restored = db.query_row("SELECT * FROM agy_delivery", [], Receipt::read)?;
        assert_eq!(restored.status, "unknown");
        restored.check_model(&db, Some("pro"))?;
        assert!(db.execute("INSERT INTO agy_delivery(device,client,thread,status) VALUES('d','next','t','sending')",[]).is_err());
        drop(db);
        std::fs::remove_file(path)?;
        Ok(())
    }

    #[test]
    fn crash_and_duplicate_fencing() -> Result<()> {
        let db = Connection::open_in_memory()?;
        init(&db)?;
        db.execute("INSERT INTO agy_delivery(device,client,thread,status) VALUES('one','client','t','sending')",[])?;
        init(&db)?;
        let row = db.query_row("SELECT * FROM agy_delivery", [], Receipt::read)?;
        assert_eq!(row.status, "unknown");
        assert!(row.check_model(&db, None).is_err());
        db.execute(
            "INSERT INTO agy_request(device,client,created) VALUES('one','client',unixepoch())",
            [],
        )?;
        row.check_model(&db, None)?;
        assert!(row.check_model(&db, Some("pro")).is_err());
        assert!(db.execute("INSERT INTO agy_delivery(device,client,thread,status) VALUES('two','other','t','sending')",[]).is_err());
        row.update(&db, "confirmed")?;
        row.update(&db, "unknown")?;
        assert_eq!(
            db.query_row("SELECT * FROM agy_delivery", [], Receipt::read)?
                .status,
            "confirmed"
        );
        Ok(())
    }
}
