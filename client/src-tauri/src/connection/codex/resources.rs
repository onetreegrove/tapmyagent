use super::*;
use crate::connection::project::clean;
const CHANGED: &str = "引用资源不可用，请移除后重新选择";
#[derive(Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Source {
    App,
    Plugin,
    Skill,
}
impl Source {
    pub(crate) fn capability(self) -> &'static str {
        match self {
            Self::App => "input.apps",
            Self::Plugin => "input.plugins",
            Self::Skill => "input.skills",
        }
    }
}
#[derive(Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub(crate) struct Resource {
    source: Source,
    name: String,
    path: String,
}
impl Resource {
    pub(super) fn wire(&self) -> Value {
        json!({"type":if self.source==Source::Skill{"skill"}else{"mention"},"name":self.name,"path":self.path})
    }
}
fn usable(v: &Value) -> Option<&str> {
    v.as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= 4096 && clean(s))
}
fn entries(source: Source, page: &Value, cwd: &str) -> Result<Vec<Resource>> {
    let mut found = vec![];
    let mut add = |row: &Value, path: String| {
        if let Some(name) = usable(&row["name"])
            .filter(|name| name.len() <= 256 && clean(&path) && path.len() <= 4096)
        {
            found.push(Resource {
                source,
                name: name.into(),
                path,
            });
        }
    };
    match source {
        Source::App => {
            for row in page["data"].as_array().ok_or(CHANGED)? {
                if row["isAccessible"] == true && row["isEnabled"] != false {
                    if let Some(id) = usable(&row["id"]) {
                        add(row, format!("app://{id}"))
                    }
                }
            }
        }
        Source::Plugin => {
            for market in page["marketplaces"].as_array().ok_or(CHANGED)? {
                let Some(group) = usable(&market["name"]) else {
                    continue;
                };
                for row in market["plugins"].as_array().ok_or(CHANGED)? {
                    if row["installed"] == true
                        && row["enabled"] != false
                        && row["availability"] != "DISABLED_BY_ADMIN"
                    {
                        if let Some(name) = usable(&row["name"]) {
                            add(row, format!("plugin://{name}@{group}"))
                        }
                    }
                }
            }
        }
        Source::Skill => {
            for group in page["data"].as_array().ok_or(CHANGED)? {
                if group["cwd"] != cwd {
                    continue;
                }
                for row in group["skills"].as_array().ok_or(CHANGED)? {
                    if row["enabled"] != false {
                        if let Some(path) = usable(&row["path"]) {
                            add(row, path.into())
                        }
                    }
                }
            }
        }
    }
    Ok(found)
}
impl Client {
    pub(crate) async fn resources(&self, thread: &str, source: Source) -> Result<Vec<Resource>> {
        let engine = self.codex_engine().await?;
        if !engine["capabilities"]
            .as_array()
            .is_some_and(|a| a.iter().any(|v| v == source.capability()))
        {
            return Err(CHANGED);
        }
        let row = self.lookup_thread(thread, false).await?;
        let cwd = usable(&row["cwd"])
            .filter(|v| v.starts_with('/') && v.len() > 1)
            .ok_or(CHANGED)?;
        let (method, mut args) = match source {
            Source::App => ("app/list", json!({"threadId":thread,"limit":100})),
            Source::Plugin => ("plugin/list", json!({"cwds":[cwd]})),
            Source::Skill => ("skills/list", json!({"cwds":[cwd]})),
        };
        timeout(DEADLINE, async {
            let mut ws = self.open(ROUTE).await?;
            let mut all = vec![];
            for id in 2..18 {
                let page = rpc(&mut ws, id, method, args.clone()).await?;
                all.extend(entries(source, &page, cwd)?);
                if page["nextCursor"].is_null() {
                    return Ok(all);
                }
                args["cursor"] = json!(usable(&page["nextCursor"]).ok_or(CHANGED)?);
            }
            Err(CHANGED)
        })
        .await
        .map_err(|_| TIMEOUT)?
    }
    pub(crate) async fn validate_resources(&self, thread: &str, items: &[Resource]) -> Result<()> {
        for source in [Source::App, Source::Plugin, Source::Skill] {
            if items.iter().any(|item| item.source == source) {
                let valid = self.resources(thread, source).await?;
                if items
                    .iter()
                    .any(|r| r.source == source && !valid.contains(r))
                {
                    return Err(CHANGED);
                }
            }
        }
        Ok(())
    }
}

#[tauri::command]
pub(crate) async fn input_resources(
    state: tauri::State<'_, crate::Session>,
    profile: String,
    thread: String,
    source: Source,
    query: String,
) -> std::result::Result<Vec<Resource>, Value> {
    if query.len() > 512 || !clean(&query) || thread.is_empty() || thread.len() > 128 {
        return Err(read_failure(CHANGED));
    }
    let c = state.lock().await.client(&profile).map_err(read_failure)?;
    let needle = query.to_lowercase();
    let rows = timeout(Duration::from_secs(10), c.resources(&thread, source))
        .await
        .map_err(|_| read_failure(TIMEOUT))?
        .map_err(read_failure)?;
    Ok(rows
        .into_iter()
        .filter(|item| {
            item.name.to_lowercase().contains(&needle) || item.path.to_lowercase().contains(&needle)
        })
        .take(24)
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_accessible_installed_or_enabled_references() {
        let apps=entries(Source::App,&json!({"data":[{"name":"one","isAccessible":false,"id":"no"},{"name":"two","isAccessible":true,"id":"ok"}]}),"/w").unwrap();
        assert_eq!(apps.len(), 1);
        assert_eq!(
            apps[0].wire(),
            json!({"type":"mention","name":"two","path":"app://ok"})
        );
        let plugins=entries(Source::Plugin,&json!({"marketplaces":[{"name":"local","plugins":[{"name":"one","installed":false},{"name":"two","installed":true}]}]}),"/w").unwrap();
        assert_eq!(plugins.len(), 1);
        assert_eq!(plugins[0].wire()["path"], "plugin://two@local");
        let skills=entries(Source::Skill,&json!({"data":[{"cwd":"/other","skills":[{"name":"one","path":"wrong"}]},{"cwd":"/w","skills":[{"name":"two","path":"ok"},{"name":"no","enabled":false,"path":"bad"}]}]}),"/w").unwrap();
        assert_eq!(skills.len(), 1);
        assert_eq!(skills[0].wire()["type"], "skill");
    }
}
