mod connection;
use connection::{Client, Result};
use serde_json::Value;
use tokio::sync::Mutex;
type Session = Mutex<Option<Client>>;

#[cfg(target_os = "android")]
fn android(app: &tauri::AppHandle) -> tauri::State<'_, tauri::plugin::PluginHandle<tauri::Wry>> {
    use tauri::Manager;
    app.state()
}

#[tauri::command]
async fn pair(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    address: String,
    code: String,
    pem: String,
    remember: bool,
) -> Result<Value> {
    let mut session = state.lock().await;
    if session.is_some() {
        return Err("请先断开原连接");
    }
    #[cfg(target_os = "android")]
    {
        android(&_app)
            .run_mobile_plugin_async::<()>("authorize", serde_json::json!({}))
            .await
            .map_err(|_| "请在系统设置中允许访问本地网络，然后重试配对")?;
    }
    let mut client = Client::pair(&address, code, &pem).await?;
    client.saved = remember && {
        #[cfg(target_os = "android")]
        {
            android(&_app)
                .run_mobile_plugin_async::<()>("saveSession", client.credentials(&pem))
                .await
                .is_ok()
        }
        #[cfg(not(target_os = "android"))]
        {
            false
        }
    };
    let device = client.info();
    *session = Some(client);
    Ok(device)
}

#[tauri::command]
async fn disconnect(_app: tauri::AppHandle, state: tauri::State<'_, Session>) -> Result<()> {
    let mut guard = state.lock().await;
    #[cfg(target_os = "android")]
    android(&_app)
        .run_mobile_plugin_async::<()>("forgetSession", serde_json::json!({}))
        .await
        .map_err(|_| "无法移除本地凭据，请重试或在系统设置中清除应用数据")?;
    *guard = None;
    Ok(())
}

#[tauri::command]
async fn session_info(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
) -> Result<Option<Value>> {
    #[cfg(target_os = "android")]
    {
        let mut session = state.lock().await;
        if session.is_none() {
            let err = "无法恢复本地凭据，请移除后重新配对";
            let record = android(&_app)
                .run_mobile_plugin_async::<Option<String>>("loadSession", serde_json::json!({}))
                .await
                .map_err(|_| err)?;
            if let Some(record) = record {
                *session = Some(Client::restore(
                    serde_json::from_str(&record).map_err(|_| err)?,
                )?);
            }
        }
        Ok(session.as_ref().map(Client::info))
    }
    #[cfg(not(target_os = "android"))]
    Ok(state.lock().await.as_ref().map(Client::info))
}

#[tauri::command]
async fn browse(
    state: tauri::State<'_, Session>,
    engine: Option<String>,
    thread: Option<String>,
    cursor: Option<String>,
) -> Result<Value> {
    let guard = state.lock().await;
    let client = guard.as_ref().ok_or("请先配对")?;
    client.page(engine, thread, cursor).await
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default();
    #[cfg(target_os = "android")]
    let builder = builder.plugin(
        tauri::plugin::Builder::<tauri::Wry>::new("local-network")
            .setup(|app, api| {
                use tauri::Manager;
                app.manage(api.register_android_plugin("com.tapmyagent.mobile", "LocalNetwork")?);
                Ok(())
            })
            .build(),
    );
    builder
        .manage(Session::default())
        .invoke_handler(tauri::generate_handler![
            pair,
            browse,
            disconnect,
            session_info
        ])
        .run(tauri::generate_context!())
        .expect("启动失败");
}
