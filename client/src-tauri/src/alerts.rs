// Notifications for subscriptions the user explicitly opened. They never
// create an engine connection or submit a response by themselves.
#[cfg(any(target_os = "android", test))]
use crate::connection::Operation;
use crate::{Result, Session};
#[cfg(target_os = "android")]
use serde_json::json;
use serde_json::Value;

#[tauri::command]
pub(crate) async fn alert_settings(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    profile: String,
    enabled: Option<bool>,
    preview: Option<bool>,
) -> Result<Value> {
    {
        let guard = state.lock().await;
        guard.check(Some(&profile))?;
        if !guard.current().is_some_and(|c| c.saved) {
            return Err("通知仅支持已保存的配对");
        }
    }
    #[cfg(target_os = "android")]
    {
        let mut args = json!({"profile":profile});
        if let Some(on) = enabled {
            args["enabled"] = json!(on);
            args["preview"] = json!(preview.unwrap_or(false));
        }
        let s = crate::android(&_app)
            .run_mobile_plugin_async::<String>("alertSettings", args)
            .await
            .map_err(|_| "无法更新通知设置")?;
        serde_json::from_str(&s).map_err(|_| "无法读取通知设置")
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (enabled, preview);
        Err("仅支持 Android")
    }
}

#[tauri::command]
pub(crate) async fn take_alert(_app: tauri::AppHandle) -> Option<Value> {
    #[cfg(target_os = "android")]
    {
        let raw = crate::android(&_app)
            .run_mobile_plugin_async::<Option<String>>("takeAlert", json!({}))
            .await
            .ok()??;
        serde_json::from_str(&raw).ok()
    }
    #[cfg(not(target_os = "android"))]
    None
}

#[cfg(target_os = "android")]
pub(crate) async fn disable(app: &tauri::AppHandle, profile: &str) -> Result<()> {
    crate::android(app)
        .run_mobile_plugin_async::<String>(
            "alertSettings",
            json!({"profile":profile,"enabled":false,"preview":false}),
        )
        .await
        .map(|_| ())
        .map_err(|_| "无法清除通知")
}

#[cfg(target_os = "android")]
pub(crate) struct Alerts {
    pub app: tauri::AppHandle,
    pub profile: String,
    pub token: String,
}
#[cfg(target_os = "android")]
impl Alerts {
    pub async fn start(&self) {
        let _ = crate::android(&self.app)
            .run_mobile_plugin_async::<()>(
                "trackTask",
                json!({"profile":self.profile,"token":self.token,"start":true}),
            )
            .await;
    }
    pub async fn post(&self, op: &Operation, kind: &str, request: &Value) {
        let Some(turn) = op.turn_id.as_deref() else {
            return;
        };
        let args = json!({"profile":self.profile,"engine":op.engine,"thread":op.thread,"turn":turn,"kind":kind,"request":request});
        let _ = crate::android(&self.app)
            .run_mobile_plugin_async::<()>("postAlert", args)
            .await;
    }
}

#[cfg(any(target_os = "android", test))]
pub(crate) fn outcome(op: &Operation, page: &Value) -> Option<&'static str> {
    let id = op.turn_id.as_deref()?;
    let row = page["data"].as_array()?.iter().find(|t| t["id"] == id)?;
    if page["stoppedByHook"] == true {
        return Some("clear");
    }
    match row["status"].as_str()? {
        "completed" => Some("completed"),
        "failed" => Some("failed"),
        "interrupted" => Some("clear"),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn only_report_the_tracked_terminal_turn() {
        let mut op = Operation::new(
            crate::connection::Engine::Codex,
            "thread".into(),
            "test".into(),
        )
        .unwrap();
        op.turn_id = Some("tracked".into());
        let mut page = json!({"data":[{"id":"other","status":"completed"},{"id":"tracked","status":"inProgress"}]});
        assert_eq!(outcome(&op, &page), None);
        page["data"][1]["status"] = json!("failed");
        assert_eq!(outcome(&op, &page), Some("failed"));
        page["data"][1]["status"] = json!("interrupted");
        assert_eq!(outcome(&op, &page), Some("clear"));
        page["data"][1]["status"] = json!("completed");
        assert_eq!(outcome(&op, &page), Some("completed"));
        page["stoppedByHook"] = json!(true);
        assert_eq!(outcome(&op, &page), Some("clear"));
    }
}

// Dropping the track also covers a pause or cancellation of drive().
#[cfg(target_os = "android")]
impl Drop for Alerts {
    fn drop(&mut self) {
        let app = self.app.clone();
        let args = json!({"profile":self.profile,"token":self.token,"start":false});
        tauri::async_runtime::spawn(async move {
            let _ = crate::android(&app)
                .run_mobile_plugin_async::<()>("trackTask", args)
                .await;
        });
    }
}
