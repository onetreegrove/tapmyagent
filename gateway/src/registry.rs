use anyhow::{Result, ensure};
use rand::{RngCore, rngs::OsRng};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    path::Path,
    time::{SystemTime, UNIX_EPOCH},
};

fn digest(s: &str) -> String {
    hex::encode(Sha256::digest(s.as_bytes()))
}
fn fresh<const N: usize>() -> Result<String> {
    let mut bytes = [0; N];
    OsRng.try_fill_bytes(&mut bytes)?;
    Ok(hex::encode(bytes))
}
fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as i64
}
pub fn valid_hex(s: &str, len: usize) -> bool {
    s.len() == len
        && s.bytes()
            .all(|c| c.is_ascii_digit() || matches!(c, b'a'..=b'f'))
}

pub struct Registry(Connection);
impl Registry {
    pub fn open(path: &Path) -> Result<Self> {
        let db = Connection::open(path)?;
        db.execute_batch("PRAGMA busy_timeout=1000;
 CREATE TABLE IF NOT EXISTS pairing(hash TEXT PRIMARY KEY, role TEXT, expires INTEGER);
 CREATE TABLE IF NOT EXISTS device(id TEXT PRIMARY KEY, hash TEXT UNIQUE, role TEXT, created INTEGER);")?;
        Ok(Self(db))
    }
    pub fn issue(&mut self, role: &str) -> Result<String> {
        ensure!(matches!(role, "operator" | "viewer"));
        let code = fresh::<16>()?;
        let tx = self
            .0
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute("DELETE FROM pairing", [])?;
        tx.execute(
            "INSERT INTO pairing VALUES(?,?,?)",
            params![digest(&code), role, now() + 300000],
        )?;
        tx.commit()?;
        Ok(code)
    }
    pub fn authorized(&self, token: &str, route: &str) -> Result<bool> {
        let hash = digest(token);
        if route == "/pair" {
            return Ok(valid_hex(token, 32)
                && self
                    .0
                    .prepare("SELECT 1 FROM pairing WHERE hash=? AND expires>?")?
                    .exists(params![hash, now()])?);
        }
        if !valid_hex(token, 64) {
            return Ok(false);
        }
        let role: Option<String> = self
            .0
            .query_row("SELECT role FROM device WHERE hash=?", [hash], |r| r.get(0))
            .optional()?;
        Ok(match role.as_deref() {
            Some("operator") => true,
            Some("viewer") => route != "/engines/codex",
            _ => false,
        })
    }
    pub fn claim(&mut self, code: &str) -> Result<Value> {
        let tx = self
            .0
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let role: String = tx.query_row(
            "DELETE FROM pairing WHERE hash=? AND expires>? RETURNING role",
            params![digest(code), now()],
            |r| r.get(0),
        )?;
        ensure!(matches!(role.as_str(), "operator" | "viewer"));
        let token = fresh::<32>()?;
        let id = fresh::<8>()?;
        tx.execute(
            "INSERT INTO device VALUES(?,?,?,?)",
            params![id, digest(&token), role, now()],
        )?;
        tx.commit()?;
        Ok(json!({"id":id,"token":token,"role":role}))
    }
    pub fn revoke(&mut self, id: &str) -> Result<()> {
        ensure!(valid_hex(id, 16));
        let tx = self
            .0
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        ensure!(
            tx.execute("DELETE FROM device WHERE id=?", [id])? == 1,
            "没有该设备"
        );
        tx.execute("DELETE FROM pairing", [])?;
        tx.commit()?;
        Ok(())
    }
    pub fn devices(&self) -> Result<Vec<Value>> {
        let mut stmt = self
            .0
            .prepare("SELECT id,role,created FROM device ORDER BY created")?;
        let rows = stmt.query_map([], |r| {
            let id: String = r.get(0)?;
            let role: String = r.get(1)?;
            let created: i64 = r.get(2)?;
            Ok(json!({ "id": id, "role": role, "created": created }))
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lifecycle() -> Result<()> {
        let mut db = Registry::open(Path::new(":memory:"))?;
        let first = db.issue("operator")?;
        let code = db.issue("viewer")?;
        assert!(db.claim(&first).is_err());
        let dev = db.claim(&code)?;
        assert!(db.claim(&code).is_err());
        let token = dev["token"].as_str().unwrap();
        assert!(db.authorized(token, "/gateway")?);
        assert!(!db.authorized(token, "/engines/codex")?);
        let next = db.issue("operator")?;
        db.revoke(dev["id"].as_str().unwrap())?;
        assert!(!db.authorized(token, "/gateway")?);
        assert!(db.claim(&next).is_err());
        Ok(())
    }
    #[test]
    fn expired() -> Result<()> {
        let mut db = Registry::open(Path::new(":memory:"))?;
        let code = db.issue("operator")?;
        db.0.execute("UPDATE pairing SET expires=0", [])?;
        assert!(!db.authorized(&code, "/pair")?);
        assert!(db.claim(&code).is_err());
        Ok(())
    }

    #[test]
    fn concurrent_claim_has_one_winner() -> Result<()> {
        use std::sync::{Arc, Barrier};
        let path = std::env::temp_dir().join(format!("tma-{}.sqlite", fresh::<16>()?));
        let mut first = Registry::open(&path)?;
        let second = Registry::open(&path)?;
        let code = first.issue("operator")?;
        let start = Arc::new(Barrier::new(2));
        let workers = [first, second].map(|mut db| {
            let start = start.clone();
            let code = code.clone();
            std::thread::spawn(move || {
                start.wait();
                db.claim(&code).is_ok()
            })
        });
        let results = workers.map(|w| w.join().unwrap());
        let devices = Registry::open(&path)?.devices()?;
        std::fs::remove_file(path)?;
        assert_ne!(results[0], results[1]);
        assert_eq!(devices.len(), 1);
        Ok(())
    }
}
