use crate::{agy::Agy, codex, desktop::Desktop};
use anyhow::Result;
use serde_json::{Value, json};
use std::{
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
use tokio::time::timeout;

#[derive(Clone)]
pub struct Engines {
    pub shared: PathBuf,
    pub agy: Option<Agy>,
    pub sample: Option<Agy>,
    pub sample_online: Arc<AtomicBool>,
    codex: Option<bool>,
}
fn describe(id: &str, name: &str, mut entry: Value, projects: bool) -> Value {
    entry["protocol"] = json!("agent-v1");
    entry["id"] = json!(id);
    entry["name"] = json!(name);
    if let Some(c) = entry["capabilities"].as_array_mut()
        && c.iter().any(|s| s == "thread.list")
    {
        for extra in [
            "activity.groups",
            "activity.snapshots",
            "activity.search",
            "project.list",
        ] {
            if (projects || extra != "project.list") && !c.iter().any(|s| s == extra) {
                c.push(json!(extra))
            }
        }
    }
    entry
}
fn offline() -> Value {
    json!({"status":"offline","capabilities":[]})
}
fn enabled(list: &Option<Vec<String>>, id: &str, default: bool) -> bool {
    list.as_ref()
        .map_or(default, |ids| ids.iter().any(|s| s == id))
}
fn codex_description(shared: &std::path::Path) -> Value {
    let availability = if codex::socket(shared).is_ok() {
        json!({"status":"online","capabilities":[
 "thread.list","thread.create","runtime.full","model.select","account.read","account.manage","account.credits","plugins.read","plugins.manage",
 "activity.file","file.download","input.files","input.apps","input.plugins","input.skills","thread.shell","thread.goal","thread.review","thread.compact"]})
    } else {
        offline()
    };
    describe("codex", "Codex", availability, true)
}
impl Engines {
    pub fn new(
        desktop: Desktop,
        shared: PathBuf,
        ids: Option<Vec<String>>,
        writable: bool,
    ) -> Result<Self> {
        // None means auto-discovery: the desktop may start after the login service.
        let codex = ids.as_ref().map(|list| list.iter().any(|id| id == "codex"));
        let sample = desktop
            .simulated
            .then(|| Agy::new(desktop.clone(), false))
            .transpose()?;
        let agy = enabled(&ids, "agy", desktop.plist.exists())
            .then(|| Agy::new(desktop, writable))
            .transpose()?;
        Ok(Self {
            shared,
            codex,
            agy,
            sample,
            sample_online: Arc::new(AtomicBool::new(true)),
        })
    }
    fn codex_enabled(&self) -> bool {
        self.codex
            .unwrap_or_else(|| self.shared.join("server.sock").exists())
    }
    pub fn allowed(&self, route: &str, operator: bool) -> bool {
        match route {
            "/pair" | "/gateway" => true,
            "/engines/codex" => operator && self.codex_enabled(),
            "/engines/agy" => self.agy.is_some(),
            "/engines/another-agent" => operator && self.sample.is_some(),
            _ => false,
        }
    }
    pub async fn list(&self, operator: bool) -> Value {
        let mut list = vec![];
        if operator && self.codex_enabled() {
            list.push(codex_description(&self.shared))
        }
        if let Some(agy) = &self.agy {
            let status = timeout(Duration::from_secs(3), agy.describe(operator))
                .await
                .ok()
                .and_then(Result::ok)
                .unwrap_or_else(offline);
            list.push(describe("agy", "Antigravity", status, true));
        }
        if self.sample.is_some() && operator {
            let status = if self.sample_online.load(Ordering::Relaxed) {
                json!({"status":"online","capabilities":["thread.list"]})
            } else {
                offline()
            };
            list.push(describe("another-agent", "Another Agent", status, false))
        }
        json!({"engines":list})
    }
}

// CLI discovery must not bind or unlink the live desktop sockets.
pub async fn list(d: Desktop, shared: PathBuf, ids: Option<Vec<String>>) -> Result<Value> {
    let mut op = vec![];
    let mut viewer = vec![];
    if enabled(&ids, "codex", shared.join("server.sock").exists()) {
        op.push(codex_description(&shared))
    }
    if enabled(&ids, "agy", d.plist.exists()) {
        let available = d.catalog().is_ok();
        let running = available && d.running();
        for (operator, out) in [(true, &mut op), (false, &mut viewer)] {
            let mut caps = vec!["thread.list", "thread.watch", "thread.archives"];
            if operator {
                caps.extend([
                    "message.receipt",
                    "desktop.inspect",
                    "desktop.files",
                    "file.download",
                    "desktop.automations",
                ]);
                if d.quota_available() {
                    caps.push("desktop.quota")
                }
                let connection = d.state.join("agy-connected");
                if running && d.state.join("agy-enabled").exists() && connection.exists() {
                    caps.extend(["message.submit", "input.paths", "input.slashSkills"]);
                    if std::fs::read_to_string(connection).is_ok_and(|s| s == "models") {
                        caps.push("desktop.models")
                    }
                    if d.state.join("agy-hooks-enabled").exists() {
                        caps.push("desktop.control")
                    }
                }
            }
            let status = if available {
                json!({"status":if running{"online"}else{"history"},"capabilities":caps})
            } else {
                offline()
            };
            out.push(describe("agy", "Antigravity", status, true))
        }
    }
    Ok(json!({"operator":op,"viewer":viewer}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn discovers_late_codex_without_bypassing_permissions() {
        let root = std::env::temp_dir().join(uuid::Uuid::new_v4().to_string());
        std::fs::create_dir(&root).unwrap();
        let desktop = Desktop {
            base: root.clone(),
            state: root.clone(),
            plist: root.join("missing"),
            version: String::new(),
            simulated: false,
        };
        let auto = Engines::new(desktop.clone(), root.clone(), None, false).unwrap();
        let denied = Engines::new(desktop, root.clone(), Some(vec![]), false).unwrap();
        let route = "/engines/codex";
        assert!(!auto.allowed(route, true));
        assert_eq!(auto.list(true).await["engines"], json!([]));
        let path = root.join("server.sock");
        let _socket = std::os::unix::net::UnixListener::bind(&path).unwrap();
        assert!(auto.allowed(route, true));
        assert_eq!(auto.list(true).await["engines"][0]["id"], "codex");
        assert!(!auto.allowed(route, false));
        assert_eq!(auto.list(false).await["engines"], json!([]));
        assert!(!denied.allowed(route, true));
        assert_eq!(denied.list(true).await["engines"], json!([]));
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(root).unwrap();
        assert!(!auto.allowed(route, true));
    }
}
