use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use std::{env, path::Component, time::SystemTime};

fn allowed(path: &Path) -> bool {
    path.components().all(|part|matches!(part,Component::Normal(name) if name.to_str().is_some_and(|s|!s.starts_with('.')&&!s.bytes().any(|b|b<32))))
        && !matches!(path.extension().and_then(|e|e.to_str()).unwrap_or_default().to_ascii_lowercase().as_str(),"pem"|"key"|"p12"|"pfx"|"jks"|"keystore"|"sqlite"|"db")
}
fn within(root: &Path, path: &Path) -> bool {
    path.strip_prefix(root)
        .is_ok_and(|rel| !rel.as_os_str().is_empty() && allowed(rel))
}
fn millis(time: std::io::Result<SystemTime>) -> u64 {
    time.ok()
        .and_then(|t| t.duration_since(SystemTime::UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_millis() as u64)
}
fn checked_file(root: &Path, path: &Path) -> Result<(fs::File, fs::Metadata)> {
    ensure!(root.is_absolute() && within(root, path) && !root.symlink_metadata()?.is_symlink());
    let base = root.canonicalize()?;
    ensure!(
        base != Path::new("/") && env::var_os("HOME").is_some_and(|home| Path::new(&home) != base)
    );
    let target = base.join(path.strip_prefix(root)?);
    ensure!(target.canonicalize()? == target && within(&base, &target));
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(&target)?;
    let meta = file.metadata()?;
    ensure!(meta.is_file() && meta.nlink() == 1 && target.canonicalize()? == target);
    let check = target.symlink_metadata()?;
    ensure!(check.ino() == meta.ino() && check.dev() == meta.dev());
    Ok((file, meta))
}

// Bind each chunk to the same file without keeping a path or an open handle
// across requests. Resolve the authorized thread root again for every read.
fn revision(m: &fs::Metadata) -> String {
    hex::encode(Sha256::digest(format!(
        "{}:{}:{}:{}:{}:{}:{}",
        m.dev(),
        m.ino(),
        m.len(),
        m.mtime(),
        m.mtime_nsec(),
        m.ctime(),
        m.ctime_nsec()
    )))
}

pub(crate) fn file_chunk(root: &Path, path: &Path, request: &Value) -> Result<Value> {
    use std::io::{Seek, SeekFrom};
    let (mut file, meta) = checked_file(root, path)?;
    let size = meta.len();
    ensure!(size <= 32 * 1024 * 1024);
    let offset = request["offset"].as_u64().context("缺少文件偏移量")?;
    let rev = revision(&meta);
    ensure!(offset == 0 || (offset < size && request["revision"] == rev));
    ensure!(offset != 0 || request["revision"].is_null());
    let mut bytes = vec![0; (size - offset).min(1024 * 1024) as usize];
    file.seek(SeekFrom::Start(offset))?;
    file.read_exact(&mut bytes)?;
    ensure!(revision(&file.metadata()?) == rev);
    Ok(
        json!({"offset":offset, "sizeBytes":size, "revision":rev, "dataBase64":STANDARD.encode(bytes)}),
    )
}

pub(crate) fn open_file(root: &Path, path: &Path, content: bool) -> Result<Value> {
    let (mut file, meta) = checked_file(root, path)?;
    if !content {
        return Ok(
            json!({"isFile":true,"isDirectory":false,"isSymlink":false,"createdAtMs":millis(meta.created()),"modifiedAtMs":millis(meta.modified()),"sizeBytes":meta.len()}),
        );
    }
    ensure!(meta.len() <= 30 * 1024 * 1024);
    let mut bytes = vec![0; meta.len() as usize];
    file.read_exact(&mut bytes)?;
    Ok(json!({"dataBase64":STANDARD.encode(bytes)}))
}
fn generations(db: &Connection) -> Result<Vec<Value>> {
    let mut stmt = db.prepare(
        "SELECT data FROM gen_metadata WHERE length(data)<32768 ORDER BY idx DESC LIMIT 2000",
    )?;
    let mut rows = stmt.query([])?;
    let (mut model, mut input, mut output, mut cached, mut used, mut window, mut samples) =
        (None, 0, 0, 0, 0, 0, 0);
    while let Some(row) = rows.next()? {
        let Ok(meta) = wire::parse(row.get_ref(0)?.as_bytes()?).and_then(|f| f.nested(1)) else {
            continue;
        };
        if model.is_none() {
            model = meta.model()
        }
        if window == 0
            && let Ok(ctx) = meta.nested(9).and_then(|f| f.nested(10))
            && ctx.count(4) > 0
            && ctx.count(1) <= ctx.count(4)
        {
            used = ctx.count(1);
            window = ctx.count(4);
        }
        if let Some((i, o, c)) = meta.nested(4).ok().and_then(|f| f.tokens()) {
            input += i;
            output += o;
            cached += c;
            samples += 1;
        }
    }
    let mut data = Vec::new();
    if let Some(name) = model {
        data.push(json!({"title":"最近生成模型","detail":name}))
    }
    if samples > 0 {
        data.push(json!({"title":format!("Token 估算 · {samples} 次生成"),"detail":format!("输入 {input} · 缓存 {cached} · 输出 {output}")}))
    }
    if window > 0 && used > 0 {
        data.push(json!({"title":"上下文剩余估算","detail":format!("{} / {window}",window-used)}))
    }
    Ok(data)
}
fn reason(error: &str) -> &'static str {
    let s = error.to_ascii_lowercase();
    if ["timeout", "timed out", "deadline"]
        .iter()
        .any(|v| s.contains(v))
    {
        "超时"
    } else if s.contains("permission") || s.contains("denied") {
        "权限不足"
    } else if s.contains("cancel") {
        "已取消"
    } else if s.contains("not found") || s.contains("does not exist") {
        "未找到资源"
    } else {
        "请在桌面查看错误详情"
    }
}
// These are the tool's recorded replacements, not a Git working-tree diff.
fn edit_excerpt(edits: &[Value], budget: &mut usize) -> Option<String> {
    let mut out = String::new();
    for (i, edit) in edits.iter().enumerate() {
        let before = edit["Target"].as_str()?;
        let after = edit["Replacement"].as_str()?;
        if before == after {
            continue;
        }
        out.push_str(&format!("@@ 替换 {} @@\n", i + 1));
        for (prefix, text) in [('-', before), ('+', after)] {
            for line in text.lines() {
                out.push(prefix);
                out.push_str(line);
                out.push('\n');
                if out.len() > (*budget).min(64 * 1024) {
                    return None;
                }
            }
        }
    }
    if out.is_empty() {
        return None;
    }
    *budget -= out.len();
    Some(out)
}

fn step(
    row: &rusqlite::Row<'_>,
    roots: &[PathBuf],
    changes: bool,
    seen: &mut HashSet<String>,
    budget: &mut usize,
) -> Result<Value> {
    let idx = row.get::<_, i64>(0)?;
    let status = row.get::<_, i64>(1)?;
    let tool = wire::parse(row.get_ref(2)?.as_bytes_or_null()?.unwrap_or_default())?.nested(4)?;
    let mut name = tool.string(2);
    if !(1..=96).contains(&name.len())
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
    {
        name = "工具"
    }
    let error = row.get_ref(3)?.as_bytes_or_null()?;
    let state = if error.is_some() {
        "失败"
    } else if status == 3 {
        "完成"
    } else if status == 7 {
        "未完成"
    } else {
        "状态待确认"
    };
    let mut path = None;
    let mut change = String::new();
    let mut excerpt = None;
    if matches!(name, "edit_file" | "write_file" | "read_file") {
        let args: Value = serde_json::from_slice(tool.bytes(3))?;
        if let Some(file) = args["Path"].as_str() {
            let p = Path::new(file);
            if name == "read_file"
                && status == 3
                && error.is_none()
                && p.file_name().is_some_and(|n| n == "SKILL.md")
                && p.ancestors()
                    .nth(2)
                    .and_then(Path::file_name)
                    .is_some_and(|n| n == "skills")
            {
                change = " · 已读取技能说明".into()
            }
            if roots.iter().any(|r| within(r, p)) {
                path = Some(file.to_string());
                if name == "edit_file" && changes {
                    let edits = args["Edits"]
                        .as_array()
                        .map(Vec::as_slice)
                        .unwrap_or(std::slice::from_ref(&args));
                    if *budget > 0
                        && status == 3
                        && error.is_none()
                        && !seen.contains(file)
                        && roots.iter().any(|r| open_file(r, p, false).is_ok())
                    {
                        excerpt = edit_excerpt(edits, budget);
                    }
                    let count = |field: &str| {
                        edits
                            .iter()
                            .filter_map(|e| e[field].as_str().filter(|v| !v.is_empty()))
                            .map(|s| s.split('\n').count())
                            .sum::<usize>()
                    };
                    change = format!(
                        " · 替换前 {} 行 → {} 行",
                        count("Target"),
                        count("Replacement")
                    );
                }
            }
        }
    }
    if changes {
        ensure!(
            status == 3
                && name != "read_file"
                && error.is_none()
                && seen.insert(path.clone().context("未记录文件")?)
        );
    }
    let detail = if let Some(bytes) = error {
        reason(wire::parse(bytes)?.string(2))
    } else {
        path.as_deref().unwrap_or_default()
    };
    let mut entry = json!({"title":format!("#{idx} · {name} · {state}{change}"),"detail":detail});
    if let Some(p) = path {
        entry["path"] = json!(p)
    }
    if let Some(diff) = excerpt {
        entry["diff"] = json!(diff);
    }
    Ok(entry)
}
fn step_list(
    db: &Connection,
    roots: &[PathBuf],
    changes: bool,
    include_edits: bool,
) -> Result<Vec<Value>> {
    let mut stmt=db.prepare("SELECT idx,status,substr(metadata,1,131072),substr(error_details,1,8192) FROM steps WHERE step_type=132 OR error_details IS NOT NULL ORDER BY idx DESC LIMIT 500")?;
    let mut rows = stmt.query([])?;
    let mut result = Vec::new();
    let mut seen = HashSet::new();
    let mut budget = if include_edits { 256 * 1024 } else { 0 };
    while let Some(r) = rows.next()? {
        if let Ok(item) = step(r, roots, changes, &mut seen, &mut budget) {
            result.push(item)
        }
    }
    Ok(result)
}
impl Desktop {
    pub fn recent_model(&self, thread: &Value) -> Option<String> {
        read(&self.steps(string(&thread["id"])).ok()?,|db|{
            let data:Vec<u8>=db.query_row("SELECT data FROM gen_metadata WHERE length(data)<=262144 ORDER BY idx DESC LIMIT 1",[],|r|r.get(0))?;
            Ok(wire::parse(&data)?.nested(1)?.model())
        }).ok().flatten()
    }
    pub fn extra(&self, method: &str, p: &Value, catalog: &Value, writable: bool) -> Result<Value> {
        let threads = array(&catalog["threads"]);
        let t = threads
            .iter()
            .find(|t| t["id"] == p["threadId"])
            .context("桌面会话不可用")?;
        let id = string(&t["id"]);
        ensure!(valid_id(id), "会话 ID 无效");
        let project = array(&catalog["projects"])
            .iter()
            .find(|x| x["id"] == t["projectId"] && x["ordinary"] == true);
        let roots: Vec<PathBuf> = project
            .into_iter()
            .flat_map(|x| array(&x["folders"]))
            .filter_map(Value::as_str)
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .collect();
        let brain = self.base.join("antigravity/brain").join(id);
        let query = string(&p["query"]);
        match method {
            "input/paths" | "input/slashSkills" => {
                ensure!(writable && self.running(), "当前不可续聊");
                ensure!(
                    project.is_some() && t["depth"] == 0 && t["archived"] != true,
                    "当前项目不可用"
                );
                ensure!(p["query"].is_string(), "搜索词过长");
                let names =
                    input::suggestions(&self.base, &roots, method == "input/slashSkills", query)?;
                return Ok(
                    json!({"data":names.into_iter().map(|n|json!({"name":n})).collect::<Vec<_>>() }),
                );
            }
            "fs/getMetadata" | "fs/readFile" => {
                let file = p["path"].as_str().context("无效文件路径")?;
                let path = if let Some(rel) = file.strip_prefix("/__agy_project__/")
                    && roots.len() == 1
                {
                    roots[0].join(rel.trim_start_matches('/'))
                } else {
                    PathBuf::from(file)
                };
                ensure!(
                    path.is_absolute() && !path.components().any(|c| c == Component::ParentDir),
                    "无效文件路径"
                );
                return roots
                    .iter()
                    .chain([&brain])
                    .find_map(|r| match (method, p.get("download")) {
                        ("fs/readFile", Some(request)) => file_chunk(r, &path, request).ok(),
                        _ => open_file(r, &path, method == "fs/readFile").ok(),
                    })
                    .context("文件不可读取，请检查项目范围、文件类型及大小");
            }
            "desktop/inspect" => {}
            _ => bail!("未知详情类型"),
        }
        let section = string(&p["section"]);
        let mut data = Vec::new();
        match section {
            "files" => {
                for name in input::suggestions(&self.base, &roots, false, query)? {
                    if name.ends_with('/') {
                        continue;
                    }
                    let path = roots[0].join(&name);
                    if roots.iter().any(|r| within(r, &path)) {
                        data.push(json!({"title":path.file_name().and_then(|s|s.to_str()),"detail":name,"path":path}))
                    }
                }
            }
            "automations" => data = input::automations(&self.base, threads),
            "resources" => data = input::resources(&self.base, &roots),
            "agents" => {
                for other in threads {
                    let parent = other["id"] == t["parentThreadId"];
                    if other["projectId"] == t["projectId"]
                        && (parent || other["parentThreadId"] == id)
                    {
                        let title = if parent { "父会话" } else { "子代理" };
                        let name = other["agentNickname"]
                            .as_str()
                            .unwrap_or_else(|| string(&other["name"]));
                        let state = if other["status"]["type"] == "active" {
                            "运行中"
                        } else {
                            "空闲"
                        };
                        data.push(json!({"title":format!("{title} · {name}"),"detail":format!("{state} · {}",string(&other["preview"])),"thread":other["id"]}));
                    }
                }
            }
            "artifacts" => {
                for file in input::entries(&brain, usize::MAX) {
                    if file.file_type().is_ok_and(|t| t.is_file())
                        && within(&brain, &file.path())
                        && matches!(
                            file.path()
                                .extension()
                                .and_then(|e| e.to_str())
                                .unwrap_or_default()
                                .to_ascii_lowercase()
                                .as_str(),
                            "md" | "txt" | "html" | "pdf" | "png" | "jpeg" | "jpg" | "webp"
                        )
                    {
                        data.push(json!({"title":file.file_name().to_string_lossy(),"path":file.path(),"detail":"桌面产物"}))
                    }
                }
            }
            "stats" => {
                let title = if t["stopped"] == true {
                    "已终止"
                } else if t["status"]["type"] == "active" {
                    "运行中"
                } else {
                    "空闲"
                };
                data.push(json!({"title":title,"detail":format!("{} 个桌面步骤",t["stepCount"])}));
                data.extend(read(&self.steps(id)?, generations)?);
            }
            "steps" | "changes" => {
                data = read(&self.steps(id)?, |db| {
                    step_list(db, &roots, section == "changes", p["includeEdits"] == true)
                })?
            }
            _ => bail!("未知详情类型"),
        }
        data.truncate(500);
        Ok(json!({"data":data}))
    }
}
