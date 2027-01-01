//! AGY operates only on an authenticated session. Side effects require a live
//! extension, a durable receipt (submit), or a fresh per-turn key (control).
mod bridge;
mod delivery;
mod live;
mod models;
use crate::desktop::Desktop;
use anyhow::{Context, Result, bail, ensure};
pub use bridge::sidecar;
use rusqlite::Connection;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::task::spawn_blocking;
use uuid::Uuid;

fn hash(s: &str) -> String {
    hex::encode(Sha256::digest(s.as_bytes()))
}
fn valid_id(s: &str) -> bool {
    (1..=96).contains(&s.len())
        && s.as_bytes()[0].is_ascii_alphanumeric()
        && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}
fn valid_message(s: &str) -> bool {
    !s.is_empty() && s == s.trim() && !s.contains('\0') && s.len() <= 8192
}
fn valid_model(s: &str) -> bool {
    (1..=128).contains(&s.len())
        && s.as_bytes()[0].is_ascii_alphanumeric()
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_.:-".contains(&b))
}
fn page<T: std::borrow::Borrow<Value>>(rows: Vec<T>, p: &Value) -> Result<Value> {
    fn num(v: &Value, default: usize) -> Result<usize> {
        if v.is_null() {
            return Ok(default);
        }
        v.as_u64()
            .and_then(|x| usize::try_from(x).ok())
            .or_else(|| v.as_str()?.parse().ok())
            .filter(|x| *x <= 9007199254740991)
            .context("分页参数错误")
    }
    let offset = num(&p["cursor"], 0)?;
    let limit = num(&p["limit"], 50)?.min(100);
    ensure!(limit > 0, "分页参数错误");
    let end = offset + limit;
    let next = (end < rows.len()).then(|| end.to_string());
    Ok(
        json!({"data":rows.iter().skip(offset).take(limit).map(|row| row.borrow()).collect::<Vec<_>>(),"nextCursor":next}),
    )
}

#[derive(Default)]
struct Session {
    operator: bool,
    watch: HashMap<String, String>,
}
struct IdleRevision {
    at: Instant,
    stamp: [u8; 32],
    thread: Value,
    project: Value,
    revision: String,
}
struct CatalogCache {
    loaded: Instant,
    checked: Instant,
    stamp: Option<[u8; 32]>,
    data: Arc<Value>,
}
struct Inner {
    models: models::Catalog,
    idle: Mutex<HashMap<(bool, String), IdleRevision>>,
    desktop: Desktop,
    db: Mutex<Connection>,
    writable: bool,
    bridge: bridge::Bridge,
    changed: tokio::sync::Notify,
    sessions: Mutex<HashMap<u64, Session>>,
    live: Mutex<live::Live>,
    cache: Mutex<Option<CatalogCache>>,
    tasks: Mutex<Vec<tokio::task::JoinHandle<()>>>,
}
#[derive(Clone)]
pub struct Agy(Arc<Inner>);
impl Agy {
    pub fn new(desktop: Desktop, writable: bool) -> Result<Self> {
        let path = desktop.state.join("devices.sqlite");
        crate::private(&path, false)?;
        let db = Connection::open_with_flags(path, rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE)?;
        db.busy_timeout(Duration::from_secs(1))?;
        let this = Self(Arc::new(Inner {
            models: Default::default(),
            idle: Default::default(),
            desktop,
            db: Mutex::new(db),
            writable,
            bridge: Default::default(),
            changed: Default::default(),
            sessions: Default::default(),
            live: Default::default(),
            cache: Default::default(),
            tasks: Default::default(),
        }));
        if writable {
            this.start_listeners()?;
        }
        Ok(this)
    }
    pub async fn stop(&self) {
        let tasks = std::mem::take(&mut *self.0.tasks.lock().unwrap());
        for t in tasks {
            t.abort();
            let _ = t.await;
        }
        if self.0.writable {
            self.0.bridge.cleanup(&self.0.desktop.state);
        }
        self.0.live.lock().unwrap().clear();
    }
    fn online(&self) -> bool {
        self.0.writable && self.0.bridge.online(&self.0.desktop.state)
    }
    fn enabled(&self) -> bool {
        self.online() && self.0.desktop.state.join("agy-hooks-enabled").exists()
    }
    // Coalesce a burst of native events before reading the desktop indexes.
    // The gateway also runs a periodic scan when no callbacks are observed.
    pub async fn changed(&self) {
        self.0.changed.notified().await;
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    fn invalidate(&self) {
        self.0.idle.lock().unwrap().clear();
        self.0.changed.notify_one();
        *self.0.cache.lock().unwrap() = None
    }
    fn catalog(&self) -> Result<Arc<Value>> {
        let mut cache = self.0.cache.lock().unwrap();
        if let Some(entry) = cache.as_ref()
            && entry.checked.elapsed() < Duration::from_millis(700)
        {
            return Ok(entry.data.clone());
        }
        let stamp = self.0.desktop.catalog_stamp();
        if let Some(entry) = cache.as_mut()
            && entry.loaded.elapsed() < Duration::from_secs(30)
            && stamp.is_some()
            && entry.stamp == stamp
        {
            entry.checked = Instant::now();
            return Ok(entry.data.clone());
        }
        let data = Arc::new(self.0.desktop.catalog()?);
        let now = Instant::now();
        let stamp = stamp.filter(|s| Some(*s) == self.0.desktop.catalog_stamp());
        *cache = Some(CatalogCache {
            loaded: now,
            checked: now,
            stamp,
            data: data.clone(),
        });
        Ok(data)
    }
    pub async fn describe(&self, operator: bool) -> Result<Value> {
        let this = self.clone();
        spawn_blocking(move || {
            this.catalog()?;
            let online = this.0.desktop.running();
            let mut caps = vec!["thread.list", "thread.watch", "thread.archives"];
            if operator && this.0.writable {
                caps.extend([
                    "message.receipt",
                    "desktop.inspect",
                    "desktop.files",
                    "file.download",
                    "desktop.automations",
                ]);
                if this.0.desktop.quota_available() {
                    caps.push("desktop.quota")
                }
                if online && this.online() {
                    if this.enabled() {
                        caps.push("desktop.control")
                    }
                    caps.extend(["message.submit", "input.paths", "input.slashSkills"]);
                    if this.0.bridge.models() {
                        caps.push("desktop.models")
                    }
                }
            }
            Ok(json!({"status":if online{"online"}else{"history"},"capabilities":caps}))
        })
        .await?
    }
    fn device(&self, token_hash: &str) -> Result<(String, bool)> {
        self.0
            .db
            .lock()
            .unwrap()
            .query_row(
                "SELECT id,role FROM device WHERE hash=?",
                [token_hash],
                |r| Ok((r.get(0)?, r.get::<_, String>(1)? == "operator")),
            )
            .context("设备已撤销")
    }
    pub fn forget(&self, peer: u64) {
        self.0.sessions.lock().unwrap().remove(&peer);
        self.0.live.lock().unwrap().forget(peer, None);
    }
    // The activity aggregator needs every root from one consistent catalog.
    // This is never dispatched by a public method name.
    pub async fn activity_roots(&self, token: &str, archived: bool) -> Result<Value> {
        let this = self.clone();
        let token_hash = hash(token);
        spawn_blocking(move || {
            this.device(&token_hash)?;
            let catalog = this.catalog()?;
            let roots = array(&catalog["threads"])?
                .iter()
                .filter(|t| t["depth"] == 0 && (t["archived"] == true) == archived)
                .cloned()
                .collect();
            let mut result = json!({"nextCursor":null});
            result["data"] = Value::Array(roots);
            Ok(result)
        })
        .await?
    }

    pub async fn rpc(
        &self,
        peer: u64,
        token: &str,
        method: &str,
        params: Value,
        has_id: bool,
    ) -> Result<Value> {
        let this = self.clone();
        let method = method.to_owned();
        let token_hash = hash(token);
        if method == "desktop/control" {
            ensure!(has_id, "需要操作权限和已订阅的桌面会话");
            return self.control(peer, token_hash, params).await;
        }
        // Register before yielding. A late catalog read cannot resurrect a
        // connection that the gateway has already forgotten.
        if method == "initialize" {
            self.0.sessions.lock().unwrap().entry(peer).or_default();
        }
        spawn_blocking(move || {
            let (device, operator) = this.device(&token_hash)?;
            let writable = operator && this.online();
            match method.as_str() {
                "model/list" if writable && this.0.bridge.models() => {
                    ensure!(has_id, "模型目录需要请求 ID");
                    let rows = this.0.models.read(|| {
                        if this.0.desktop.simulated {
                            Ok(Vec::new())
                        } else {
                            Desktop::model_output()
                        }
                    })?;
                    ensure!(this.device(&token_hash)?.1, "设备已撤销");
                    return page(rows, &params);
                }
                "desktop/quota" => {
                    ensure!(
                        operator && this.0.writable && has_id,
                        "查看额度需要操作设备权限"
                    );
                    let result = this.0.desktop.quota(params["force"] == true)?;
                    ensure!(this.device(&token_hash)?.1, "设备已撤销");
                    return Ok(result);
                }
                "message/submit" | "message/receipt" if this.0.writable => {
                    ensure!(operator && has_id, "只读设备不可续聊");
                    return this.delivery(&device, &method, &params);
                }
                "desktop/inspect" | "fs/getMetadata" | "fs/readFile" => {
                    ensure!(
                        operator && has_id && this.0.writable,
                        "该操作需要操作设备权限"
                    );
                    let catalog = this.catalog()?;
                    if method == "desktop/inspect" && params["section"] == "events" {
                        let thread = row(&catalog, &params["threadId"])?;
                        let id = thread["id"].as_str().context("桌面会话不可用")?;
                        let data = this.0.live.lock().unwrap().history(id);
                        return Ok(json!({"data":data}));
                    }
                    return this.0.desktop.extra(&method, &params, &catalog, writable);
                }
                "input/paths" | "input/slashSkills" => {
                    ensure!(writable && this.0.desktop.running(), "当前不可续聊");
                    let catalog = this.catalog()?;
                    return this.0.desktop.extra(&method, &params, &catalog, writable);
                }
                "thread/unsubscribe" => {
                    this.0
                        .live
                        .lock()
                        .unwrap()
                        .forget(peer, params["threadId"].as_str());
                }
                _ => {}
            }
            this.read_rpc(peer, operator, writable, &method, &params)
        })
        .await?
    }

    fn read_rpc(
        &self,
        peer: u64,
        operator: bool,
        writable: bool,
        method: &str,
        p: &Value,
    ) -> Result<Value> {
        match method {
            "initialize" => {
                self.catalog()?;
                self.0
                    .sessions
                    .lock()
                    .unwrap()
                    .get_mut(&peer)
                    .context("设备已断开")?
                    .operator = operator;
                return Ok(json!({}));
            }
            "initialized" => return Ok(json!({})),
            "model/list"
            | "skills/list"
            | "thread/backgroundTerminals/list"
            | "thread/queue/list" => return Ok(json!({"data":[]})),
            "account/read" => return Ok(json!({"account":null})),
            "thread/goal/get" => return Ok(json!({"goal":null})),
            "thread/unsubscribe" => {
                if let Some(s) = self.0.sessions.lock().unwrap().get_mut(&peer) {
                    s.watch.remove(p["threadId"].as_str().unwrap_or(""));
                }
                return Ok(json!({"status":"unsubscribed"}));
            }
            _ => {}
        }
        let catalog = self.catalog()?;
        let threads = array(&catalog["threads"])?;
        match method {
            "project/list" => {
                let mut data = Vec::new();
                for project in array(&catalog["projects"])? {
                    let roots = array(&project["folders"])?
                        .iter()
                        .map(|path| json!({"path":path}))
                        .collect::<Vec<_>>();
                    data.push(json!({"id":project["id"],"name":project["name"],"roots":roots}));
                }
                return page(data, p);
            }
            "thread/list" => {
                let query = p["searchTerm"].as_str().unwrap_or("").to_lowercase();
                let mut rows: Vec<_> = threads
                    .iter()
                    .filter(|t| {
                        (p["archived"] == true) == (t["archived"] == true)
                            && (if p["ancestorThreadId"]
                                .as_str()
                                .is_some_and(|s| !s.is_empty())
                            {
                                t["parentThreadId"] == p["ancestorThreadId"]
                            } else {
                                t["depth"] == 0
                            })
                            && (p.get("projectId").is_none() || t["projectId"] == p["projectId"])
                            && (p["cwd"].as_str().is_none_or(str::is_empty) || p["cwd"] == t["cwd"])
                            && (p["includedThreadIds"].is_null()
                                || p["includedThreadIds"]
                                    .as_array()
                                    .is_some_and(|ids| ids.contains(&t["id"])))
                            && (query.is_empty()
                                || format!(
                                    "{} {}",
                                    t["name"].as_str().unwrap_or(""),
                                    t["cwd"].as_str().unwrap_or("")
                                )
                                .to_lowercase()
                                .contains(&query))
                    })
                    .collect();
                if p["sortDirection"] == "asc" {
                    rows.reverse()
                }
                return page(rows, p);
            }
            "thread/loaded/list" => {
                let sessions = self.0.sessions.lock().unwrap();
                return page(
                    threads
                        .iter()
                        .filter(|t| {
                            t["depth"] == 0
                                && t["archived"] != true
                                && (t["status"]["type"] == "active"
                                    || sessions.get(&peer).is_some_and(|s| {
                                        s.watch.contains_key(t["id"].as_str().unwrap_or(""))
                                    }))
                        })
                        .map(|t| t["id"].clone())
                        .collect(),
                    p,
                );
            }
            "thread/read" | "thread/resume" | "thread/turns/list" | "thread/items/list" => {}
            _ => bail!("AGY 桌面仅支持查看"),
        }
        let t = row(&catalog, &p["threadId"])?;
        let id = t["id"].as_str().context("桌面会话不可用")?;
        if method == "thread/read" {
            return Ok(json!({"thread":t}));
        }
        if method == "thread/resume" {
            let (mut result, rev, mut turns) = self.snapshot(t, &catalog, writable)?;
            let mut sessions = self.0.sessions.lock().unwrap();
            let s = sessions.get_mut(&peer).context("设备已断开")?;
            ensure!(
                s.watch.contains_key(id) || s.watch.len() < 32,
                "已达到会话订阅上限"
            );
            s.watch.insert(id.into(), rev);
            drop(sessions);
            if writable && let Some(model) = self.0.desktop.recent_model(t) {
                result["desktopModel"] = json!(model)
            }
            turns.reverse();
            result["initialTurnsPage"] = page(turns, &p["initialTurnsPage"])?;
            return Ok(result);
        }
        let Value::Array(mut turns) = self.0.desktop.history(t)? else {
            bail!("桌面历史无效")
        };
        if method == "thread/turns/list" {
            turns.reverse();
            return page(turns, p);
        }
        let turn = turns
            .iter()
            .find(|t| t["id"] == p["turnId"])
            .context("找不到此回合")?;
        page(
            array(&turn["items"])?
                .iter()
                .map(|item| json!({"item":item,"turnId":turn["id"]}))
                .collect(),
            p,
        )
    }

    fn snapshot(
        &self,
        t: &Value,
        catalog: &Value,
        writable: bool,
    ) -> Result<(Value, String, Vec<Value>)> {
        let id = t["id"].as_str().context("桌面会话不可用")?;
        let (history, partial) = self.0.desktop.history_snapshot(t)?;
        let Value::Array(turns) = history else {
            bail!("桌面历史无效")
        };
        let eligible = t["depth"] == 0
            && t["archived"] != true
            && t["stopped"] != true
            && array(&catalog["projects"])?
                .iter()
                .any(|p| p["id"] == t["projectId"] && p["ordinary"] == true);
        let mut result = json!({"thread":t,"cwd":t["cwd"],"modelProvider":"agy-desktop","desktopQueue":eligible});
        if eligible && writable {
            if t["status"]["type"] == "idle"
                && let Ok(head) = self.0.desktop.cached_head(id)
                && head["step"] == t["stepCount"]
                && head["cwd"] == t["cwd"]
                && let Some(last) = turns
                    .last()
                    .and_then(|v| v["items"].as_array())
                    .and_then(|a| a.last())
            {
                let published = if !head["stopped"].is_null() {
                    last["type"] == "userMessage"
                        && last["id"] == format!("step-{}", head["stopped"]["index"])
                        && last["content"][0]["text"] == head["stopped"]["text"]
                } else {
                    last["type"] == "agentMessage"
                        && last["id"]
                            == format!("step-{}", head["step"].as_i64().unwrap_or_default() - 1)
                        && last["text"] == head["reply"]
                };
                if published {
                    result["inputRevision"] = head["revision"].clone();
                }
            }
            if self.enabled()
                && let Some(live) = self
                    .0
                    .live
                    .lock()
                    .unwrap()
                    .snapshot(id, t["status"]["type"] == "active")
            {
                result["desktopLive"] = live
            }
        }
        if partial {
            result["historyPartial"] = json!(true);
        }
        result["thread"]["canAcceptDirectInput"] = json!(result["inputRevision"].is_string());
        // Hash the serialized snapshot without duplicating the entire history
        // on every subscription poll.
        let mut digest = Sha256::new();
        serde_json::to_writer(
            &mut digest,
            &(
                t,
                writable,
                &result["inputRevision"],
                &turns,
                &result["desktopLive"],
                partial,
            ),
        )?;
        Ok((result, hex::encode(digest.finalize()), turns))
    }

    pub async fn poll(&self) -> Result<Vec<Value>> {
        let this = self.clone();
        spawn_blocking(move || {
            if this.0.writable {
                this.reconcile_pending()?
            }
            if !this.enabled() {
                this.0.live.lock().unwrap().clear()
            }
            let watches: Vec<_> = this
                .0
                .sessions
                .lock()
                .unwrap()
                .iter()
                .flat_map(|(&peer, s)| {
                    s.watch
                        .iter()
                        .map(move |(id, old)| (peer, s.operator, id.clone(), old.clone()))
                })
                .collect();
            let mut revisions = HashMap::new();
            let mut changes = Vec::new();
            for (peer, operator, id, old) in watches {
                let writable = operator && this.online();
                let next = revisions.entry((writable, id.clone())).or_insert_with(|| {
                    let Ok(cat) = this.catalog() else {
                        return "unavailable".to_string();
                    };
                    let Ok(t) = row(&cat, &json!(id)) else {
                        return "missing".to_string();
                    };
                    let key = (writable, id.clone());
                    let stamp = if t["status"]["type"] == "idle"
                        && this.0.live.lock().unwrap().snapshot(&id, false).is_none()
                    {
                        this.0.desktop.idle_stamp(&id)
                    } else {
                        None
                    };
                    let project = cat["projects"]
                        .as_array()
                        .and_then(|ps| ps.iter().find(|p| p["id"] == t["projectId"]));
                    if let Some(entry) = this.0.idle.lock().unwrap().get(&key)
                        && Some(entry.stamp) == stamp
                        && entry.at.elapsed() < Duration::from_secs(8)
                        && entry.thread == *t
                        && Some(&entry.project) == project
                    {
                        return entry.revision.clone();
                    }
                    let Ok((result, rev, _)) = this.snapshot(t, &cat, writable) else {
                        this.0.idle.lock().unwrap().remove(&key);
                        return "unavailable".into();
                    };
                    if let (Some(stamp), Some(project)) = (stamp, project)
                        && result["desktopLive"].is_null()
                        && Some(stamp) == this.0.desktop.idle_stamp(&id)
                    {
                        this.0.idle.lock().unwrap().insert(
                            key,
                            IdleRevision {
                                at: Instant::now(),
                                stamp,
                                thread: t.clone(),
                                project: project.clone(),
                                revision: rev.clone(),
                            },
                        );
                    } else {
                        this.0.idle.lock().unwrap().remove(&key);
                    }
                    rev
                });
                if old == *next {
                    continue;
                }
                let mut sessions = this.0.sessions.lock().unwrap();
                let Some(session) = sessions.get_mut(&peer) else {
                    continue;
                };
                if session.watch.get(&id) != Some(&old) {
                    continue;
                }
                if next == "missing" {
                    session.watch.remove(&id);
                } else {
                    session.watch.insert(id.clone(), next.clone());
                }
                let state = match next.as_str() {
                    "missing" | "unavailable" => next.as_str(),
                    _ => "changed",
                };
                changes.push(json!({"peer":peer,"threadId":id,"state":state}));
            }
            this.0
                .idle
                .lock()
                .unwrap()
                .retain(|key, _| revisions.contains_key(key));
            Ok(changes)
        })
        .await?
    }
}
fn array(value: &Value) -> Result<&Vec<Value>> {
    value.as_array().context("AGY 桌面数据无效")
}
fn row<'a>(catalog: &'a Value, id: &Value) -> Result<&'a Value> {
    array(&catalog["threads"])?
        .iter()
        .find(|t| t["id"] == *id)
        .context("桌面会话不可用")
}
