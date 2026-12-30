mod connection;
use connection::{Client, Result};
use serde_json::Value;
use tokio::sync::Mutex;
type Session = Mutex<Option<Client>>;

#[tauri::command]
async fn pair(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    address: String,
    code: String,
    pem: String,
) -> Result<Value> {
    let mut session = state.lock().await;
    if session.is_some() {
        return Err("请先断开原连接");
    }
    #[cfg(target_os = "android")]
    {
        use tauri::Manager;
        _app.state::<tauri::plugin::PluginHandle<tauri::Wry>>()
            .run_mobile_plugin_async::<()>("authorize", serde_json::json!({}))
            .await
            .map_err(|_| "请在系统设置中允许访问本地网络，然后重试配对")?;
    }
    let (client, device) = Client::pair(&address, code, &pem).await?;
    *session = Some(client);
    Ok(device)
}

#[tauri::command]
async fn disconnect(state: tauri::State<'_, Session>) -> Result<()> {
    *state.lock().await = None;
    Ok(())
}

#[tauri::command]
async fn session_info(state: tauri::State<'_, Session>) -> Result<Option<String>> {
    Ok(state.lock().await.as_ref().map(Client::address))
}

#[tauri::command]
async fn browse(
    state: tauri::State<'_, Session>,
    engine: Option<String>,
    thread: Option<String>,
) -> Result<Value> {
    let guard = state.lock().await;
    let client = guard.as_ref().ok_or("请先配对")?;
    client.browse(engine, thread).await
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
