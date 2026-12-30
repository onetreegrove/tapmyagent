use super::*;
use chrono::{DateTime, SecondsFormat};
use regex::Regex;
use std::{
    collections::{BTreeSet, VecDeque},
    env,
    sync::LazyLock,
};

fn config(file: &Path) -> Value {
    if file
        .symlink_metadata()
        .is_ok_and(|m| m.is_file() && m.len() < 1048576)
        && let Ok(data) = fs::read(file)
        && let Ok(value) = serde_json::from_slice(&data)
    {
        return value;
    }
    Value::Null
}
pub(super) fn entries(dir: &Path, limit: usize) -> Vec<fs::DirEntry> {
    let mut entries: Vec<_> = fs::read_dir(dir)
        .into_iter()
        .flatten()
        .flatten()
        .take(limit)
        .collect();
    entries.sort_by_key(|e| e.file_name());
    entries
}
fn skill(path: &Path, fallback: &str) -> Result<(String, String)> {
    static NAME: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^[\p{L}\p{N}_.-]{1,100}$").unwrap());
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    ensure!(file.metadata()?.is_file());
    let mut raw = Vec::new();
    file.take(16384).read_to_end(&mut raw)?;
    let value = String::from_utf8_lossy(&raw).replace("\r\n", "\n");
    let header = value.strip_prefix("---\n").context("missing metadata")?;
    let mut lines = header.lines();
    let mut yaml = String::new();
    loop {
        let line = lines.next().context("missing footer")?;
        if line == "---" {
            break;
        }
        yaml.push_str(line);
        yaml.push('\n');
    }
    let meta: serde_yaml::Value = serde_yaml::from_str(&yaml)?;
    ensure!(
        meta["disable-slash-command"].as_bool() != Some(true)
            && meta["user-invocable"].as_bool() != Some(false)
    );
    let name = if meta["name"].is_null() {
        fallback
    } else {
        meta["name"].as_str().context("missing name")?
    };
    ensure!(NAME.is_match(name));
    Ok((
        name.into(),
        truncate(meta["description"].as_str().unwrap_or_default(), 400).into(),
    ))
}
fn skills(base: &Path, roots: &[PathBuf], needle: &str) -> Vec<Value> {
    let mut dirs: Vec<_> = roots
        .iter()
        .flat_map(|r| [r.join(".agents/skills"), r.join(".agent/skills")])
        .collect();
    dirs.extend([base.join("config/skills"), base.join("skills")]);
    for r in roots.iter().map(Some).chain([None]) {
        let dir = r.map_or_else(|| base.join("config"), |p| p.join(".agents"));
        let settings = config(&dir.join("skills.json"));
        for v in array(&settings["entries"]).iter().take(32) {
            if v["enabled"] == false {
                continue;
            }
            let Some(path) = v["path"].as_str() else {
                continue;
            };
            let full = if let Some(rel) = path.strip_prefix("~/") {
                let Some(home) = env::var_os("HOME") else {
                    continue;
                };
                PathBuf::from(home).join(rel)
            } else {
                r.unwrap_or(&dir).join(path)
            };
            if let Ok(path) = full.canonicalize()
                && (r.is_none()
                    || roots
                        .iter()
                        .any(|root| path.starts_with(root) && &path != root))
            {
                dirs.push(path);
            }
        }
    }
    for plugin in entries(&base.join("config/plugins"), 500) {
        if plugin.file_type().is_ok_and(|t| t.is_dir()) {
            dirs.push(plugin.path().join("skills"))
        }
    }
    let deadline = Instant::now() + Duration::from_millis(120);
    let mut seen = HashSet::new();
    let mut names = HashSet::new();
    let mut result = Vec::new();
    for dir in dirs {
        if Instant::now() > deadline || result.len() >= 350 {
            break;
        }
        if !seen.insert(dir.clone()) {
            continue;
        }
        for e in entries(&dir, 500) {
            if Instant::now() > deadline || result.len() >= 350 {
                break;
            }
            if !e
                .file_type()
                .is_ok_and(|ty| ty.is_dir() || (dir.starts_with(base) && ty.is_symlink()))
            {
                continue;
            }
            if let Ok((name, description)) =
                skill(&e.path().join("SKILL.md"), &e.file_name().to_string_lossy())
                && name.to_lowercase().contains(needle)
                && names.insert(name.clone())
            {
                let kind = if roots.iter().any(|r| dir.starts_with(r)) {
                    "项目"
                } else {
                    "全局"
                };
                result.push(json!({"title":name,"detail":format!("{kind}技能 · {description}")}));
            }
        }
    }
    result
}
pub(super) fn resources(base: &Path, roots: &[PathBuf]) -> Vec<Value> {
    let mut data = skills(base, roots, "");
    if let Some(servers) = config(&base.join("config/mcp_config.json"))["mcpServers"].as_object() {
        for (title, server) in servers.iter().take(80) {
            data.push(json!({"title":title,"detail":if server["disabled"]==true{"MCP · 已禁用"}else{"MCP · 已配置"}}));
        }
    }
    for e in entries(&base.join("config/plugins"), 500) {
        if e.file_type().is_ok_and(|ty| ty.is_dir()) {
            data.push(json!({"title":e.file_name().to_string_lossy(),"detail":"插件目录"}))
        }
    }
    data
}
pub(super) fn suggestions(
    base: &Path,
    roots: &[PathBuf],
    slash: bool,
    query: &str,
) -> Result<Vec<String>> {
    ensure!(query.encode_utf16().count() <= 128, "搜索词过长");
    let needle = query.to_lowercase();
    let roots = &roots[..roots.len().min(8)];
    if slash {
        let mut seen = HashSet::new();
        return Ok(["run-workflow", "automation"]
            .into_iter()
            .filter(|s| s.contains(&needle))
            .map(str::to_owned)
            .chain(
                skills(base, roots, &needle)
                    .into_iter()
                    .map(|s| string(&s["title"]).to_owned()),
            )
            .filter(|s| seen.insert(s.clone()))
            .take(24)
            .collect());
    }
    if needle.is_empty() {
        return Ok(Vec::new());
    }
    let mut queue: VecDeque<_> = roots.iter().map(|root| (root, String::new())).collect();
    let mut found = BTreeSet::new();
    let deadline = Instant::now() + Duration::from_millis(100);
    let mut budget = 12000;
    'outer: while let Some((root, relative)) = queue.pop_front() {
        if Instant::now() > deadline {
            break;
        }
        let Ok(files) = fs::read_dir(root.join(&relative)) else {
            continue;
        };
        for entry in files.flatten() {
            if budget == 0 || found.len() >= 24 || Instant::now() > deadline {
                break 'outer;
            }
            budget -= 1;
            let Ok(ty) = entry.file_type() else { continue };
            let Ok(name) = entry.file_name().into_string() else {
                continue;
            };
            if name.starts_with('.')
                || name.bytes().any(|b| b < 32)
                || (!ty.is_file() && !ty.is_dir())
                || ty.is_dir()
                    && matches!(
                        name.as_str(),
                        "node_modules" | "build" | "dist" | "target" | "vendor"
                    )
            {
                continue;
            }
            let item = format!("{relative}{name}{}", if ty.is_dir() { "/" } else { "" });
            if ty.is_dir() && queue.len() < 1000 {
                queue.push_back((root, item.clone()));
            }
            if item.to_lowercase().contains(&needle) {
                found.insert(if roots.len() > 1 {
                    root.join(&item).to_string_lossy().to_string()
                } else {
                    item
                });
            }
        }
    }
    Ok(found.into_iter().collect())
}
pub(super) fn automations(base: &Path, threads: &[Value]) -> Vec<Value> {
    static CRON: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^(?:CRON_TZ=[A-Za-z_+0-9/-]+ )?[0-9*,/ -]{9,100}$").unwrap());
    let settings = config(&base.join("config/config.json"));
    let mut rows = Vec::new();
    for e in entries(&base.join("config/sidecars"), 500) {
        if rows.len() >= 480 {
            break;
        }
        if !e.file_type().is_ok_and(|ty| ty.is_dir()) {
            continue;
        }
        let spec = config(&e.path().join("sidecar.json"));
        if spec["builtin"] != "schedule" {
            continue;
        }
        let key = e.file_name().to_string_lossy().to_string();
        let item = &settings["sidecars"][&key];
        let mut detail = if item["enabled"] == true {
            "已启用"
        } else {
            "未启用"
        }
        .to_owned();
        if let Some(cron) = array(&spec["args"])
            .first()
            .and_then(Value::as_str)
            .filter(|s| CRON.is_match(s))
        {
            detail.push_str(" · ");
            detail.push_str(cron);
        }
        rows.push(json!({"title":truncate(spec["display_name"].as_str().unwrap_or(&key),160),"detail":detail}));
        for t in threads
            .iter()
            .filter(|t| t["depth"] == 0 && t["projectId"] == item["projectId"])
            .take(5)
        {
            let mut status = if t["archived"] == true {
                "已归档"
            } else if t["stopped"] == true {
                "已终止"
            } else if t["status"]["type"] == "active" {
                "运行中"
            } else {
                "空闲"
            }
            .to_owned();
            if let Some(date) = t["updatedAt"]
                .as_i64()
                .filter(|&v| v != 0)
                .and_then(|n| DateTime::from_timestamp(n, 0))
            {
                status.push_str(" · ");
                status.push_str(&date.to_rfc3339_opts(SecondsFormat::Millis, true));
            }
            rows.push(json!({"title":format!("↳ {}",string(&t["name"])),"thread":t["id"],"detail":status}));
        }
    }
    rows
}
