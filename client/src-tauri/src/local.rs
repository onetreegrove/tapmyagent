// Optional Android data has an independent format and lifetime. A broken
// reading cache must never prevent recovery of a pending send.
use crate::{Result, Session};
use serde::Deserialize;
#[cfg(target_os = "android")]
use serde_json::json;
use serde_json::Value;

#[derive(Deserialize, Clone, Copy)]
#[serde(rename_all = "camelCase")]
pub(crate) enum Kind {
    Drafts,
    Reading,
    Phrases,
}

impl Kind {
    fn name(self, profile: &str) -> Result<String> {
        let id = uuid::Uuid::parse_str(profile).map_err(|_| "配对标识无效")?;
        Ok(format!(
            "local-{id}-{}",
            match self {
                Self::Drafts => "drafts",
                Self::Reading => "reading",
                Self::Phrases => "phrases",
            }
        ))
    }
    fn check(self, profile: &str, v: &Value) -> Result<()> {
        let limit = match self {
            Self::Drafts | Self::Phrases => 512 * 1024,
            Self::Reading => 1024 * 1024,
        };
        if !v.is_null()
            && (v["version"] != 1
                || v["profile"] != profile
                || !v["items"].is_array()
                || v.to_string().len() > limit)
        {
            return Err("本地数据超出容量或格式无效");
        }
        Ok(())
    }
}

#[tauri::command]
pub(crate) async fn local_data(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    profile: String,
    kind: Kind,
    write: bool,
    value: Option<Value>,
) -> Result<Value> {
    let session = state.lock().await;
    session.check(Some(&profile))?;
    if !session.current().is_some_and(|c| c.saved) {
        return Err("仅支持加密保存的配对");
    }
    let name = kind.name(&profile)?;
    let value = value.unwrap_or(Value::Null);
    kind.check(&profile, &value)?;
    #[cfg(target_os = "android")]
    {
        let data = crate::android(&_app)
            .run_mobile_plugin_async::<Option<String>>(
                "localData",
                json!({"name":name,"write":write,"value":value}),
            )
            .await
            .map_err(|_| "无法读写本地加密数据")?;
        if let Some(s) = data {
            let v = serde_json::from_str(&s).map_err(|_| "无法读取本地数据")?;
            kind.check(&profile, &v)?;
            return Ok(v);
        }
        Ok(Value::Null)
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (name, write);
        Err("仅支持 Android")
    }
}

#[cfg(target_os = "android")]
pub(crate) async fn remove(app: &tauri::AppHandle, profile: &str) -> Result<()> {
    for kind in [Kind::Drafts, Kind::Reading, Kind::Phrases] {
        crate::android(app)
            .run_mobile_plugin_async::<()>(
                "localData",
                json!({"name":kind.name(profile)?,"write":true,"value":null}),
            )
            .await
            .map_err(|_| "无法清除配对的本地数据")?;
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn stores_reject_cross_pairing_versions_and_excess_size() {
        let id = uuid::Uuid::new_v4().to_string();
        assert!(Kind::Drafts.name("../").is_err());
        assert_ne!(Kind::Drafts.name(&id), Kind::Reading.name(&id));
        let mut v = json!({"version":1,"profile":id,"items":[]});
        assert!(Kind::Drafts.check(&id, &v).is_ok());
        assert!(Kind::Drafts.check("other", &v).is_err());
        v["version"] = json!(2);
        assert!(Kind::Reading.check(&id, &v).is_err());
        v["version"] = json!(1);
        v["items"] = json!(["x".repeat(524288)]);
        assert!(Kind::Drafts.check(&id, &v).is_err());
        assert!(Kind::Reading.check(&id, &v).is_ok());
    }
}
