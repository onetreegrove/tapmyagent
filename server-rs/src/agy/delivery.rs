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
    fn update(&self, db: &Connection, status: &str) -> Result<()> {
        db.execute("UPDATE agy_delivery SET status=? WHERE device=? AND client=? AND status IN ('sending','submitted','unknown')",params![status,self.device,self.client])?;
        Ok(())
    }
    fn reconcile(&self, db: &Connection, desktop: &Desktop) -> Result<&str> {
        if matches!(self.status.as_str(), "sending" | "submitted" | "unknown")
            && let (Some(project), Some(step), Some(digest)) =
                (&self.project, self.step, &self.digest)
            && let Ok(Some(body)) = desktop.appended(&self.thread, project, step)
            && hash(&format!("{}\0{body}", self.client)) == *digest
        {
            self.update(db, "confirmed")?;
            return Ok("confirmed");
        }
        Ok(&self.status)
    }
}
pub(super) fn init(db: &Connection) -> Result<()> {
    db.execute_batch(
        "CREATE TABLE IF NOT EXISTS agy_delivery(
            device TEXT,client TEXT,thread TEXT,project TEXT,revision TEXT,step INTEGER,
            digest TEXT,status TEXT,PRIMARY KEY(device,client));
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
        let db = self.0.db.lock().unwrap();
        let rows = db
            .prepare(
                "SELECT * FROM agy_delivery WHERE status IN ('sending','submitted','unknown')",
            )?
            .query_map([], Receipt::read)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for r in rows {
            r.reconcile(&db, &self.0.desktop)?;
        }
        Ok(())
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
                return Ok(status(r.reconcile(&db, &self.0.desktop)?));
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
            return Ok(status(r.reconcile(&db, &self.0.desktop)?));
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
            let _ = spawn_blocking(move || {
                let _ = r.update(&this.0.db.lock().unwrap(), &outcome);
                this.invalidate();
            })
            .await;
        });
        Ok(status("sending"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn crash_and_duplicate_fencing() -> Result<()> {
        let db = Connection::open_in_memory()?;
        init(&db)?;
        db.execute("INSERT INTO agy_delivery(device,client,thread,status) VALUES('one','client','t','sending')",[])?;
        init(&db)?;
        let row = db.query_row("SELECT * FROM agy_delivery", [], Receipt::read)?;
        assert_eq!(row.status, "unknown");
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
