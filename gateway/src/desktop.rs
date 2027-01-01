//! Read only the public fields of the verified Antigravity desktop layout.
mod details;
pub(crate) use details::{file_chunk, open_file};
mod input;
mod quota;
mod wire;
use anyhow::{Context, Result, bail, ensure};
use percent_encoding::{AsciiSet, NON_ALPHANUMERIC, percent_decode_str, utf8_percent_encode};
use rusqlite::{Connection, OpenFlags, OptionalExtension, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fs,
    io::{Read, Write},
    os::fd::AsRawFd,
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    time::{Duration, Instant},
};
use url::Url;

#[derive(Clone)]
pub struct Desktop {
    pub base: PathBuf,
    pub state: PathBuf,
    pub plist: PathBuf,
    pub version: String,
    pub simulated: bool,
}

fn cli() -> Option<PathBuf> {
    let home = PathBuf::from(std::env::var_os("HOME")?);
    [
        home.join(".local/bin/agy"),
        "/opt/homebrew/bin/agy".into(),
        "/usr/local/bin/agy".into(),
    ]
    .into_iter()
    .find(|p| {
        p.metadata()
            .is_ok_and(|m| m.is_file() && m.mode() & 0o111 != 0)
    })
}
// Bound subprocess output and lifetime even if a descendant holds stdout open.
fn capture(cmd: &mut Command, budget: Duration, limit: usize) -> Result<Vec<u8>> {
    let mut child = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let mut out = child.stdout.take().context("missing stdout")?;
    let result = (|| {
        // Prevent an inherited pipe from blocking the worker past the deadline.
        ensure!(unsafe { libc::fcntl(out.as_raw_fd(), libc::F_SETFL, libc::O_NONBLOCK) } >= 0);
        let deadline = Instant::now() + budget;
        let mut data = Vec::new();
        let mut buf = [0; 8192];
        loop {
            ensure!(Instant::now() < deadline);
            match out.read(&mut buf) {
                Ok(0) if let Some(status) = child.try_wait()? => {
                    ensure!(status.success());
                    return Ok(data);
                }
                Ok(0) => {}
                Ok(n) => {
                    ensure!(data.len() + n <= limit);
                    data.extend_from_slice(&buf[..n]);
                    continue;
                }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                Err(e) => return Err(e.into()),
            }
            std::thread::sleep(Duration::from_millis(2));
        }
    })();
    if result.is_err() {
        let _ = child.kill();
        let _ = child.wait();
    }
    result
}

fn read<T>(path: &Path, f: impl FnOnce(&Connection) -> Result<T>) -> Result<T> {
    // macOS maps /tmp to /private/tmp. Resolve ancestors once; never follow a database symlink.
    let path = path
        .parent()
        .context("数据库目录异常")?
        .canonicalize()?
        .join(path.file_name().context("数据库文件异常")?);
    let stat = path.symlink_metadata()?;
    ensure!(
        stat.is_file() && stat.uid() == unsafe { libc::getuid() },
        "数据库文件异常"
    );
    let wal = PathBuf::from(format!("{}-wal", path.display()));
    let mut flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NOFOLLOW;
    let immutable = !wal.try_exists()?;
    let conn = if immutable {
        flags |= OpenFlags::SQLITE_OPEN_URI;
        let mut uri = Url::from_file_path(&path).map_err(|_| anyhow::anyhow!("数据库文件异常"))?;
        uri.set_query(Some("immutable=1"));
        Connection::open_with_flags(uri.as_str(), flags)?
    } else {
        Connection::open_with_flags(&path, flags)?
    };
    conn.execute_batch("PRAGMA query_only=ON; PRAGMA busy_timeout=120")?;
    let result = f(&conn)?;
    if immutable {
        let end = path.symlink_metadata()?;
        ensure!(
            !wal.try_exists()? && stat.modified()? == end.modified()? && stat.ino() == end.ino(),
            "桌面正在更新，请重试"
        );
    }
    Ok(result)
}
fn valid_id(id: &str) -> bool {
    (1..=96).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}
fn truncate(text: &str, max: usize) -> &str {
    let mut n = 0;
    for (i, c) in text.char_indices() {
        n += c.len_utf16();
        if n > max {
            return &text[..i];
        }
    }
    text
}
fn hash(value: Value) -> String {
    hex::encode(Sha256::digest(value.to_string()))
}
fn array(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or_default()
}
fn string(v: &Value) -> &str {
    v.as_str().unwrap_or_default()
}
fn nonempty(s: Option<String>, default: &str) -> String {
    s.filter(|v| !v.is_empty())
        .unwrap_or_else(|| default.to_owned())
}

#[derive(Debug)]
struct Message {
    idx: i64,
    user: bool,
    text: String,
}
fn split(body: &str, offsets: &[u8], user: bool) -> Result<Vec<Message>> {
    if body.is_empty() || offsets.is_empty() {
        return Ok(vec![]);
    }
    let entries: Vec<(i64, usize)> = serde_json::from_slice(offsets)?;
    let mut result = Vec::with_capacity(entries.len());
    for (i, &(idx, start)) in entries.iter().enumerate() {
        let end = entries.get(i + 1).map_or(body.len(), |e| e.1);
        ensure!((0..=9007199254740991).contains(&idx), "索引格式已变化");
        let part = body.get(start..end).context("索引格式已变化")?;
        result.push(Message {
            idx,
            user,
            text: part.strip_suffix('\n').unwrap_or(part).into(),
        });
    }
    Ok(result)
}
fn chunk(row: &rusqlite::Row<'_>, body: usize, offsets: usize, user: bool) -> Result<Vec<Message>> {
    let raw = row.get_ref(offsets)?;
    split(
        row.get_ref(body)?.as_str_or_null()?.unwrap_or_default(),
        raw.as_bytes_or_null()?.unwrap_or_default(),
        user,
    )
}
fn turns(messages: BTreeMap<i64, Message>, active: bool) -> Value {
    let mut result = Vec::<Value>::new();
    for Message { idx, user, text } in messages.into_values() {
        if text.trim().is_empty() {
            continue;
        }
        if user || result.is_empty() {
            result.push(json!({"id":format!("turn-{idx}"),"status":"completed","itemsView":"summary","items":[]}));
        }
        let id = format!("step-{idx}");
        let short = truncate(&text, 512000);
        let text = if short.len() < text.len() {
            format!("{short}\n（超长内容已截断）")
        } else {
            text
        };
        let item = if user {
            json!({"id":id,"type":"userMessage","content":[{"type":"text","text":text,"text_elements":[]}]})
        } else {
            json!({"id":id,"type":"agentMessage","text":text})
        };
        result.last_mut().unwrap()["items"]
            .as_array_mut()
            .unwrap()
            .push(item);
    }
    if active && let Some(last) = result.last_mut() {
        last["status"] = json!("inProgress")
    }
    Value::Array(result)
}

impl Desktop {
    pub fn model_output() -> Result<Vec<u8>> {
        let Some(path) = cli() else {
            return Ok(Vec::new());
        };
        capture(
            Command::new(path)
                .arg("models")
                .current_dir(std::env::var_os("HOME").context("missing home")?),
            Duration::from_secs(12),
            128 * 1024,
        )
    }

    fn index(&self) -> PathBuf {
        self.base.join("antigravity/conversation_summaries.db")
    }
    fn steps(&self, id: &str) -> Result<PathBuf> {
        ensure!(valid_id(id), "会话 ID 无效");
        Ok(self
            .base
            .join("antigravity/conversations")
            .join(format!("{id}.db")))
    }
    fn check(&self, fresh: bool) -> Result<()> {
        if self.simulated {
            return Ok(());
        }
        // Read-only snapshots share a short validation window. Submissions and
        // native turn controls always verify the installed version afresh.
        struct Verified {
            plist: PathBuf,
            version: String,
            at: Instant,
        }
        static VERIFIED: std::sync::Mutex<Option<Verified>> = std::sync::Mutex::new(None);
        let mut slot = VERIFIED
            .lock()
            .map_err(|_| anyhow::anyhow!("AGY 版本检查不可用"))?;
        if !fresh
            && slot.as_ref().is_some_and(|v| {
                v.plist == self.plist
                    && v.version == self.version
                    && v.at.elapsed() < Duration::from_secs(5)
            })
        {
            return Ok(());
        }
        *slot = None;
        let out = capture(
            Command::new("/usr/bin/plutil")
                .args(["-extract", "CFBundleShortVersionString", "raw"])
                .arg(&self.plist),
            Duration::from_secs(2),
            4096,
        )?;
        ensure!(
            String::from_utf8_lossy(&out).trim() == self.version,
            "AGY 版本尚未验证，同步已暂停"
        );
        *slot = Some(Verified {
            plist: self.plist.clone(),
            version: self.version.clone(),
            at: Instant::now(),
        });
        Ok(())
    }
    pub fn running(&self) -> bool {
        self.simulated
            || capture(
                Command::new("/usr/bin/pgrep").args([
                    "-a",
                    "-u",
                    &unsafe { libc::getuid() }.to_string(),
                    "-x",
                    "Antigravity",
                ]),
                Duration::from_secs(1),
                4096,
            )
            .is_ok()
    }
    fn projects(&self) -> Result<Vec<Value>> {
        const ESCAPE: &AsciiSet = &NON_ALPHANUMERIC
            .remove(b'-')
            .remove(b'_')
            .remove(b'.')
            .remove(b'!')
            .remove(b'~')
            .remove(b'*')
            .remove(b'\'')
            .remove(b'(')
            .remove(b')');
        let mut result = Vec::new();
        let mut paths = fs::read_dir(self.base.join("config/projects"))?
            .collect::<std::io::Result<Vec<_>>>()?;
        paths.sort_by_key(|e| e.file_name());
        let mut indexes = HashMap::new();
        for e in paths {
            if !e.file_type()?.is_file() || e.path().extension().is_none_or(|s| s != "json") {
                continue;
            }
            let p: Value = serde_json::from_slice(&fs::read(e.path())?)?;
            let id = string(&p["id"]);
            if id.is_empty() {
                continue;
            }
            let name = p["name"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("未命名项目")
                .replace(['/', '\\', '\r', '\n'], "／");
            let name = truncate(&name, 150);
            let folders: Vec<_> = array(&p["projectResources"]["resources"])
                .iter()
                .filter_map(|r| {
                    let uri = r["folderUri"]
                        .as_str()
                        .filter(|v| !v.is_empty())
                        .or_else(|| r["gitFolder"]["folderUri"].as_str())?;
                    let url = Url::parse(uri).ok()?;
                    if url.scheme() != "file" {
                        return None;
                    }
                    percent_decode_str(url.path())
                        .decode_utf8()
                        .ok()
                        .map(|s| s.into_owned())
                })
                .collect();
            let ordinary = (p["sidecar"].is_null() || p["sidecar"] == false) && !folders.is_empty();
            let project = json!({"id":id,"ordinary":ordinary,"name":name,"path":format!("agy://{}/{name}",utf8_percent_encode(id,ESCAPE)),"folders":folders});
            if let Some(i) = indexes.get(id) {
                result[*i] = project
            } else {
                indexes.insert(id.to_string(), result.len());
                result.push(project)
            }
        }
        Ok(result)
    }
    pub fn catalog(&self) -> Result<Value> {
        self.check(false)?;
        let projects = self.projects()?;
        let by_id: HashMap<_, _> = projects.iter().map(|p| (string(&p["id"]), p)).collect();
        let threads = read(&self.index(), |db| {
            let has = |table: &str, name: &str| {
                db.query_row(
                    "SELECT EXISTS(SELECT 1 FROM pragma_table_info(?) WHERE name=?)",
                    [table, name],
                    |r| r.get::<_, bool>(0),
                )
            };
            let mut columns = Vec::new();
            for col in ["preview", "parent_conversation_id", "agent_name", "killed"] {
                columns.push(if has("conversation_summaries", col)? {
                    col
                } else {
                    "NULL"
                });
            }
            columns.push(if has("conversations_fts", "archived")? {
                "conversation_id IN (SELECT conversation_id FROM conversations_fts WHERE archived=1)"
            } else {
                "0"
            });
            let mut stmt = db.prepare(&format!(
                "SELECT conversation_id, project_id, title, CAST(strftime('%s', last_modified_time) AS INTEGER),
                        not_fully_idle, status, step_count, nesting_depth, {}
                 FROM conversation_summaries
                 WHERE source='' AND app_data_dir='antigravity' AND step_count>0
                 ORDER BY last_modified_time DESC, conversation_id",
                columns.join(",")
            ))?;
            let mut rows = stmt.query([])?;
            let mut result = Vec::new();
            while let Some(r) = rows.next()? {
                let get = |col: usize| r.get::<_, Option<String>>(col);
                let flag =
                    |col: usize| r.get::<_, Option<bool>>(col).map(Option::unwrap_or_default);
                let id = get(0)?.unwrap_or_default();
                let Some(project) = by_id.get(get(1)?.unwrap_or_default().as_str()) else {
                    continue;
                };
                if !valid_id(&id) {
                    continue;
                }
                let at = r.get::<_, Option<i64>>(3)?.unwrap_or_default();
                let active = flag(4)? || get(5)?.as_deref() == Some("CASCADE_RUN_STATUS_RUNNING");
                result.push(json!({
                    "id": id, "sessionId": id, "projectId": project["id"], "cwd": project["path"],
                    "name": truncate(&nonempty(get(2)?, "桌面会话"), 250),
                    "preview": truncate(&get(8)?.unwrap_or_default(), 300),
                    "archived": flag(12)?, "depth": r.get::<_, Option<i64>>(7)?.unwrap_or_default(),
                    "parentThreadId": get(9)?.filter(|s| !s.is_empty()),
                    "agentNickname": get(10)?.filter(|s| !s.is_empty()), "stopped": flag(11)?,
                    "createdAt": at, "updatedAt": at, "recencyAt": at,
                    "historyMode": "paginated", "modelProvider": "agy-desktop",
                    "canAcceptDirectInput": false, "source": "app",
                    "status": {"type": if active { "active" } else { "idle" }, "activeFlags": []},
                    "stepCount": r.get::<_, i64>(6)?
                }));
            }
            Ok(result)
        })?;
        let mut catalog = json!({});
        catalog["threads"] = Value::Array(threads);
        catalog["projects"] = Value::Array(projects);
        Ok(catalog)
    }
    // Only extend read-only catalog reuse when all source files are unchanged.
    pub fn catalog_stamp(&self) -> Option<[u8; 32]> {
        self.check(false).ok()?;
        let db = self.index();
        let mut paths = vec![db.clone(), db.with_extension("db-wal"), self.plist.clone()];
        for entry in fs::read_dir(self.base.join("config/projects")).ok()? {
            let path = entry.ok()?.path();
            if path.extension().is_some_and(|ext| ext == "json") {
                paths.push(path)
            }
        }
        paths.sort();
        self.file_stamp(paths)
    }
    // Poll hint only. Never reuse this for delivery or input authorization.
    pub fn idle_stamp(&self, id: &str) -> Option<[u8; 32]> {
        let db = self.index();
        let steps = self.steps(id).ok()?;
        self.file_stamp([
            db.clone(),
            db.with_extension("db-wal"),
            steps.clone(),
            steps.with_extension("db-wal"),
            self.state.join(format!("agy-stop-{id}.json")),
        ])
    }
    fn file_stamp(&self, paths: impl IntoIterator<Item = PathBuf>) -> Option<[u8; 32]> {
        let db = self.index();
        let mut digest = Sha256::new();
        for path in paths {
            digest.update(path.as_os_str().as_encoded_bytes());
            digest.update([0]);
            match path.symlink_metadata() {
                Ok(m) if m.is_file() => {
                    digest.update([1]);
                    for v in [
                        m.dev(),
                        m.ino(),
                        m.len(),
                        m.mtime() as u64,
                        m.mtime_nsec() as u64,
                        m.ctime() as u64,
                        m.ctime_nsec() as u64,
                    ] {
                        digest.update(v.to_le_bytes());
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound && path != db => {
                    digest.update([0])
                }
                _ => return None,
            }
        }
        Some(digest.finalize().into())
    }
    pub fn history(&self, thread: &Value) -> Result<Value> {
        Ok(self.history_snapshot(thread)?.0)
    }
    pub fn history_snapshot(&self, thread: &Value) -> Result<(Value, bool)> {
        let id = string(&thread["id"]);
        let steps = self.steps(id)?;
        let mut messages = read(&self.index(), |db| {
            let mut stmt = db.prepare(
                "SELECT user_body, agent_body, user_step_byte_offsets, agent_step_byte_offsets
                 FROM conversations_fts WHERE conversation_id=? AND chunk_index>=0 ORDER BY chunk_index"
            )?;
            let mut rows = stmt.query([id])?;
            let mut messages = BTreeMap::new();
            while let Some(row) = rows.next()? {
                for m in chunk(row, 0, 2, true)?
                    .into_iter()
                    .chain(chunk(row, 1, 3, false)?)
                {
                    messages.insert(m.idx, m);
                }
            }
            Ok(messages)
        })?;
        let active = thread["status"]["type"] == "active";
        let mut partial = false;
        if active {
            let pending = read(&steps, |db| {
                let mut additions = BTreeMap::new();
                let mut stmt = db.prepare(
                    "SELECT idx, step_type, status, step_payload FROM steps
                     WHERE idx>=? AND step_type IN (14,15) ORDER BY idx LIMIT 41",
                )?;
                let mut rows =
                    stmt.query([thread["stepCount"].as_i64().context("步骤计数无效")?])?;
                let mut seen = !messages.is_empty();
                while let Some(row) = rows.next()? {
                    ensure!(additions.len() < 40, "实时记录超出单次读取上限");
                    let idx = row.get(0)?;
                    let user = row.get::<_, i64>(1)? == 14;
                    let payload = row.get_ref(3)?.as_bytes()?;
                    let text = if user {
                        let bytes = wire::parse(payload)?.nested(19)?.bytes(2);
                        ensure!(!bytes.is_empty(), "缺少用户文本");
                        seen = true;
                        std::str::from_utf8(bytes)?
                    } else if seen && matches!(row.get::<_, i64>(2)?, 3 | 8) {
                        let visible = wire::visible(payload)?;
                        ensure!(!visible.is_empty(), "无法核对公开文本");
                        visible
                    } else {
                        continue;
                    };
                    if !text.is_empty() {
                        additions.insert(
                            idx,
                            Message {
                                idx,
                                user,
                                text: text.into(),
                            },
                        );
                    }
                }
                Ok(additions)
            });
            match pending {
                Ok(rows) => messages.extend(rows),
                Err(_) => partial = true,
            }
        }
        Ok((turns(messages, active), partial))
    }
    pub fn active_turn(&self, id: &str) -> Result<Option<String>> {
        self.check(true)?;
        if !valid_id(id) {
            return Ok(None);
        }
        let catalog = self.catalog()?;
        let Some(t) = array(&catalog["threads"]).iter().find(|t| t["id"] == id) else {
            return Ok(None);
        };
        if t["depth"] != 0
            || t["stopped"] == true
            || t["archived"] == true
            || t["status"]["type"] != "active"
            || !array(&catalog["projects"])
                .iter()
                .any(|p| p["id"] == t["projectId"] && p["ordinary"] == true)
        {
            return Ok(None);
        }
        read(&self.steps(id)?, |db| {
            let idx = db
                .query_row(
                    "SELECT idx FROM steps WHERE step_type=14 ORDER BY idx DESC LIMIT 1",
                    [],
                    |r| r.get::<_, i64>(0),
                )
                .optional()?;
            Ok(idx.map(|n| json!([t["projectId"], n]).to_string()))
        })
    }
    pub fn record_stop(&self, id: &str, turn: &str) -> Result<()> {
        let last = read(&self.steps(id)?, |db| {
            Ok(db
                .query_row(
                    "SELECT idx, step_type, status, (SELECT max(idx) FROM steps WHERE step_type=14)
                 FROM steps ORDER BY idx DESC LIMIT 1",
                    [],
                    |r| {
                        Ok((
                            r.get::<_, i64>(0)?,
                            r.get::<_, i64>(1)?,
                            r.get::<_, i64>(2)?,
                            r.get::<_, Option<i64>>(3)?,
                        ))
                    },
                )
                .optional()?)
        })?;
        let Some((idx, 14 | 132, 3, Some(input))) = last else {
            return Ok(());
        };
        let (project, at): (String, i64) = serde_json::from_str(turn)?;
        if input != at {
            return Ok(());
        }
        let target = self.state.join(format!("agy-stop-{id}.json"));
        let tmp = target.with_extension(uuid::Uuid::new_v4().to_string());
        let mut file = fs::OpenOptions::new()
            .create_new(true)
            .write(true)
            .mode(0o600)
            .open(&tmp)?;
        write!(
            file,
            "{}",
            json!({"id":id,"project":project,"input":input,"step":idx+1})
        )?;
        fs::rename(tmp, target)?;
        Ok(())
    }
    pub fn appended(&self, id: &str, project: &str, step: i64) -> Result<Option<String>> {
        self.check(false)?;
        if !valid_id(id) || id.starts_with('-') {
            return Ok(None);
        }
        read(&self.index(), |db| {
            let mut stmt = db.prepare(
                "SELECT user_body, user_step_byte_offsets FROM conversations_fts f
                 JOIN conversation_summaries s ON f.conversation_id=s.conversation_id
                 WHERE s.conversation_id=? AND s.project_id=? AND s.source='' AND s.app_data_dir='antigravity'
                   AND s.nesting_depth=0 AND f.chunk_index>=0 AND f.chunk_first_step<=? AND f.chunk_last_step>=?"
            )?;
            let mut rows = stmt.query(params![id, project, step, step])?;
            let mut text = None;
            while let Some(r) = rows.next()? {
                for m in chunk(r, 0, 1, true)?.into_iter().filter(|m| m.idx == step) {
                    if text.is_some() {
                        return Ok(None);
                    }
                    text = Some(m.text);
                }
            }
            Ok(text)
        })
    }
    pub fn head(&self, id: &str) -> Result<Value> {
        self.check(true)?;
        self.cached_head(id)
    }
    pub fn cached_head(&self, id: &str) -> Result<Value> {
        self.check(false)?;
        if !valid_id(id) || id.starts_with('-') {
            return Ok(Value::Null);
        }
        let row = read(&self.index(), |db| {
            Ok(db.query_row(
                "SELECT project_id, step_count, last_modified_time FROM conversation_summaries s
                 WHERE conversation_id=? AND source='' AND app_data_dir='antigravity' AND nesting_depth=0
                   AND not_fully_idle=0 AND status='CASCADE_RUN_STATUS_IDLE' AND step_count>0
                   AND (SELECT max(archived) FROM conversations_fts f WHERE f.conversation_id=s.conversation_id)=0",
                [id],
                |r| Ok((r.get::<_,String>(0)?, r.get::<_,i64>(1)?, r.get::<_,String>(2)?))
            ).optional()?)
        })?;
        let Some((project, step, modified)) = row else {
            return Ok(Value::Null);
        };
        let Some(p) = self
            .projects()?
            .into_iter()
            .find(|p| p["id"] == project && p["ordinary"] == true)
        else {
            return Ok(Value::Null);
        };
        let last = read(&self.steps(id)?, |db| {
            Ok(db
                .query_row(
                    "SELECT idx,step_type,status FROM steps ORDER BY idx DESC LIMIT 1",
                    [],
                    |r| {
                        Ok((
                            r.get::<_, i64>(0)?,
                            r.get::<_, i64>(1)?,
                            r.get::<_, i64>(2)?,
                        ))
                    },
                )
                .optional()?)
        })?;
        let Some((idx, kind, 3)) = last else {
            return Ok(Value::Null);
        };
        if idx != step - 1 {
            return Ok(Value::Null);
        }
        if matches!(kind, 14 | 132) {
            let file = self.state.join(format!("agy-stop-{id}.json"));
            if !file.exists()
                || crate::private(&file, false).is_err()
                || file.metadata()?.len() > 1024
            {
                return Ok(Value::Null);
            }
            let record: Value = serde_json::from_slice(&fs::read(file)?)?;
            let Some(input) = record["input"].as_i64() else {
                return Ok(Value::Null);
            };
            if record["id"] != id
                || record["project"] != project
                || record["step"] != step
                || !array(&self.catalog()?["threads"]).iter().any(|t| {
                    t["id"] == id
                        && t["projectId"] == project
                        && t["stepCount"] == step
                        && t["stopped"] == false
                        && t["archived"] == false
                        && t["depth"] == 0
                        && t["status"]["type"] == "idle"
                })
            {
                return Ok(Value::Null);
            }
            let Some(text) = self
                .appended(id, &project, input)?
                .filter(|s| !s.trim().is_empty())
            else {
                return Ok(Value::Null);
            };
            let stopped = json!({"index":input,"text":text});
            let revision = hash(json!(["stopped", id, project, step, modified, stopped]));
            return Ok(
                json!({"revision":revision,"step":step,"project":project,"cwd":p["path"],"stopped":stopped}),
            );
        }
        if kind != 15 {
            return Ok(Value::Null);
        }
        let tail = read(&self.index(), |db| {
            let mut stmt = db.prepare(
                "SELECT user_body, agent_body, user_step_byte_offsets, agent_step_byte_offsets
                 FROM conversations_fts WHERE conversation_id=? AND chunk_index>=0 AND chunk_last_step>=?"
            )?;
            let mut rows = stmt.query(params![id, idx])?;
            let mut tail = Vec::new();
            while let Some(r) = rows.next()? {
                tail.extend(
                    chunk(r, 0, 2, true)?
                        .into_iter()
                        .chain(chunk(r, 1, 3, false)?)
                        .filter(|m| m.idx >= idx),
                )
            }
            Ok(tail)
        })?;
        let [reply] = tail.as_slice() else {
            return Ok(Value::Null);
        };
        if reply.idx != idx || reply.user || reply.text.trim().is_empty() {
            return Ok(Value::Null);
        }
        let revision = hash(json!([id, project, step, modified, reply.text]));
        Ok(
            json!({"revision":revision,"step":step,"project":project,"cwd":p["path"],"reply":reply.text}),
        )
    }
}
#[cfg(test)]
mod tests;
