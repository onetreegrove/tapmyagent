use super::*;
use project::clean;
const ROUTE: &str = "/engines/codex";
const BAD: &str = "扩展信息不完整或已变化，请刷新后重试";
const DENY: &str = "此扩展操作不可用";
const UNKNOWN: &str = "扩展操作未确认，请在 Mac 核对，不会自动重试";

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
pub(crate) enum Action {
    List,
    Detail,
    Skill {
        name: String,
    },
    Install,
    Uninstall,
    Checkout,
    Delete,
    Save {
        path: String,
        visibility: String,
        targets: Vec<Target>,
    },
    Update {
        visibility: String,
        targets: Vec<Target>,
    },
}
#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Target {
    principal_type: String,
    principal_id: String,
    role: String,
}
fn field(v: &Value) -> Option<&str> {
    v.as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= 4096 && clean(s))
}
fn share(visibility: &str, targets: &[Target]) -> Result<Value> {
    if !matches!(visibility, "UNLISTED" | "PRIVATE")
        || targets.len() > 100
        || targets.iter().any(|t| {
            !matches!(t.role.as_str(), "reader" | "editor")
                || !matches!(t.principal_type.as_str(), "user" | "group" | "workspace")
                || t.principal_id.trim().is_empty()
                || t.principal_id.len() > 320
                || !clean(&t.principal_id)
        })
    {
        return Err("请检查共享范围、目标 ID 和角色");
    }
    Ok(json!({"discoverability":visibility,"shareTargets":targets}))
}
fn shared_entry(v: &Value) -> Result<Value> {
    let p = &v["plugin"];
    let context = &p["shareContext"];
    let id = field(&p["remotePluginId"])
        .or_else(|| field(&context["remotePluginId"]))
        .or_else(|| field(&p["id"]))
        .ok_or(BAD)?;
    let mut targets = vec![];
    for t in context["sharePrincipals"].as_array().into_iter().flatten() {
        if matches!(t["role"].as_str(), Some("reader" | "editor")) {
            targets.push(json!({"role":t["role"],"principalType":field(&t["principalType"]).ok_or(BAD)?,"principalId":field(&t["principalId"]).ok_or(BAD)?}));
        }
    }
    Ok(
        json!({"id":id,"name":field(&p["name"]).ok_or(BAD)?,"version":field(&p["version"]),"path":field(&v["localPluginPath"]),
        "visibility":field(&context["discoverability"]),"targets":targets,"url":field(&context["shareUrl"]).filter(|s|s.starts_with("https://"))}),
    )
}
fn catalog(page: &Value, rows: &mut Vec<Value>) -> Result<bool> {
    let mut partial = page["marketplaceLoadErrors"]
        .as_array()
        .is_some_and(|v| !v.is_empty());
    for market in page["marketplaces"].as_array().ok_or(BAD)? {
        let group = field(&market["name"]).ok_or(BAD)?;
        for p in market["plugins"].as_array().ok_or(BAD)? {
            let id = field(&p["id"]).ok_or(BAD)?;
            if rows.len() >= 1000 {
                partial = true;
                break;
            }
            let row = json!({"id":id,"name":field(&p["name"]).ok_or(BAD)?,"market":group,"path":field(&market["path"]),
                "remote":field(&p["remotePluginId"]),"version":field(&p["version"]),"installed":p["installed"]==true,
                "enabled":p["enabled"]==true,"description":field(&p["interface"]["shortDescription"]),
                "available":p["availability"]!="DISABLED_BY_ADMIN"&&p["installPolicy"]!="NOT_AVAILABLE"&&p["mustShowInstallationInterstitial"]!=true});
            if let Some(old) = rows.iter_mut().find(|v| v["id"] == id) {
                if row["installed"] == true {
                    *old = row;
                }
            } else {
                rows.push(row);
            }
        }
    }
    Ok(partial)
}
impl Action {
    fn write(&self) -> bool {
        !matches!(self, Self::List | Self::Detail | Self::Skill { .. })
    }
    fn prepare(&self, shared: bool, row: &Value) -> Result<(&'static str, Value)> {
        let id = field(&row["id"]);
        let selector = || {
            let mut args = json!({"pluginName":row["name"]});
            if let Some(path) = field(&row["path"]) {
                args["marketplacePath"] = json!(path);
            } else {
                args["remoteMarketplaceName"] = row["market"].clone();
            }
            args
        };
        match self {
            Self::Detail if !shared => Ok(("plugin/read", selector())),
            Self::Skill { name }
                if !shared
                    && row["remote"].is_string()
                    && !name.is_empty()
                    && name.len() <= 256
                    && clean(name) =>
            {
                Ok((
                    "plugin/skill/read",
                    json!({"remoteMarketplaceName":row["market"],"remotePluginId":row["remote"],"skillName":name}),
                ))
            }
            Self::Install if !shared && row["installed"] == false && row["available"] == true => {
                Ok(("plugin/install", selector()))
            }
            Self::Uninstall if !shared && row["installed"] == true => {
                Ok(("plugin/uninstall", json!({"pluginId":id.ok_or(BAD)?})))
            }
            Self::Checkout if shared => Ok((
                "plugin/share/checkout",
                json!({"remotePluginId":id.ok_or(BAD)?}),
            )),
            Self::Delete if shared => Ok((
                "plugin/share/delete",
                json!({"remotePluginId":id.ok_or(BAD)?}),
            )),
            Self::Update {
                visibility,
                targets,
            } if shared => {
                let mut params = share(visibility, targets)?;
                params["remotePluginId"] = json!(id.ok_or(BAD)?);
                Ok(("plugin/share/updateTargets", params))
            }
            Self::Save {
                path,
                visibility,
                targets,
            } if shared
                && path.len() <= 4096
                && path.starts_with('/')
                && clean(path)
                && !path[1..].split('/').any(|s| matches!(s, "" | "." | "..")) =>
            {
                let mut params = share(visibility, targets)?;
                params["pluginPath"] = json!(path);
                if let Some(id) = id {
                    params["remotePluginId"] = json!(id);
                }
                Ok(("plugin/share/save", params))
            }
            _ => Err(DENY),
        }
    }
}
impl Client {
    async fn plugins(
        &self,
        shared: bool,
        action: Action,
        row: Value,
        previous: Value,
    ) -> Result<Value> {
        self.has_feature(
            Engine::Codex,
            if action.write() {
                "plugins.manage"
            } else {
                "plugins.read"
            },
        )
        .await?;
        let owner = self.account_info().await?;
        if shared && owner["type"] != "chatgpt" {
            return Err("共享扩展需要在 Mac 登录 ChatGPT");
        }
        if !matches!(action, Action::List) && owner != previous {
            return Err(BAD);
        }
        let mut rows = vec![];
        let mut partial = false;
        if shared {
            let page = self.call(ROUTE, "plugin/share/list", json!({})).await?;
            for item in page["data"].as_array().ok_or(BAD)? {
                if rows.len() >= 500 {
                    partial = true;
                    break;
                }
                rows.push(shared_entry(item)?);
            }
        } else {
            let mut any = false;
            for method in ["plugin/list", "plugin/installed"] {
                match self.call(ROUTE, method, json!({})).await {
                    Ok(page) => {
                        partial |= catalog(&page, &mut rows)?;
                        any = true;
                    }
                    Err(REVOKED) => return Err(REVOKED),
                    Err(_) => partial = true,
                }
            }
            if !any {
                return Err(BAD);
            }
        }
        if self.account_info().await? != owner {
            return Err(BAD);
        }
        if matches!(action, Action::List) {
            return Ok(json!({"rows":rows,"partial":partial,"owner":owner}));
        }
        if !(rows.contains(&row) || matches!(action, Action::Save { .. }) && row.is_null()) {
            return Err(BAD);
        }
        if action.write() && self.pending.is_some() {
            return Err("请先核对待处理消息");
        }
        let (method, args) = action.prepare(shared, &row)?;
        let response = match self.call(ROUTE, method, args).await {
            Ok(v) if v.is_object() => v,
            Err(REVOKED) => return Err(REVOKED),
            Err(REJECTED) => return Err("Codex 拒绝了该扩展操作"),
            _ if action.write() => return Err(UNKNOWN),
            _ => return Err(BAD),
        };
        match action {
            Action::Detail => {
                let p = &response["plugin"];
                let skills: Vec<_> = p["skills"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|s| field(&s["name"]))
                    .take(100)
                    .collect();
                Ok(
                    json!({"description":field(&p["description"]),"skills":skills,"hooks":p["hooks"].as_array().map(Vec::len),"apps":p["apps"].as_array().map(Vec::len)}),
                )
            }
            Action::Skill { .. } => Ok(
                json!({"contents":response["contents"].as_str().map(|s|s.chars().take(32768).collect::<String>())}),
            ),
            _ => Ok(
                json!({"authRequired":response["appsNeedingAuth"].as_array().is_some_and(|a|!a.is_empty())}),
            ),
        }
    }
}

#[tauri::command]
pub(crate) async fn plugin_action(
    state: tauri::State<'_, crate::Session>,
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: String,
    shared: bool,
    action: Action,
    row: Value,
    previous: Value,
) -> std::result::Result<Value, Value> {
    let _gate = if action.write() {
        Some(
            writer
                .gate
                .try_write()
                .map_err(|_| read_failure("请先暂停跟踪或等待当前操作完成"))?,
        )
    } else {
        None
    };
    let c = state.lock().await.client(&profile).map_err(read_failure)?;
    c.plugins(shared, action, row, previous)
        .await
        .map_err(read_failure)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn no_install_around_policy_or_owner_override() {
        let data = json!({"marketplaces":[{"name":"central","plugins":[{"id":"x","name":"x","installed":false,"availability":"DISABLED_BY_ADMIN"}]}]});
        let mut rows = vec![];
        catalog(&data, &mut rows).unwrap();
        assert!(Action::Install.prepare(false, &rows[0]).is_err());
        assert!(Action::Delete.prepare(false, &rows[0]).is_err());
        let entry=shared_entry(&json!({"plugin":{"id":"a","name":"x","shareContext":{"remotePluginId":"r","sharePrincipals":[{"role":"owner"}]}}})).unwrap();
        assert_eq!(entry["targets"], json!([]));
        assert_eq!(
            Action::Checkout.prepare(true, &entry).unwrap().1["remotePluginId"],
            "r"
        );
        assert!(share(
            "PRIVATE",
            &[Target {
                principal_type: "user".into(),
                principal_id: "one".into(),
                role: "owner".into()
            }]
        )
        .is_err());
    }
}
