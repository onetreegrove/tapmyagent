mod connection;
mod turn;
use connection::profiles::Profiles;
use connection::{Client, Result};
use serde_json::Value;
use tokio::sync::Mutex;
type Session = Mutex<Profiles>;

#[cfg(target_os = "android")]
fn android(app: &tauri::AppHandle) -> tauri::State<'_, tauri::plugin::PluginHandle<tauri::Wry>> {
    use tauri::Manager;
    app.state()
}

#[tauri::command]
async fn copy_code(_app: tauri::AppHandle, text: String) -> Result<()> {
    #[cfg(target_os = "android")]
    return android(&_app)
        .run_mobile_plugin_async::<()>("copyCode", serde_json::json!({"text":text}))
        .await
        .map_err(|_| "复制失败");
    #[cfg(not(target_os = "android"))]
    {
        let _ = text;
        Err("仅支持 Android")
    }
}

#[derive(serde::Deserialize)]
struct PairRequest {
    profile: Option<String>,
    address: String,
    code: String,
    pem: String,
    remember: bool,
}

#[tauri::command]
async fn pair(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, turn::Writer>,
    request: PairRequest,
    progress: tauri::ipc::Channel<String>,
) -> Result<Value> {
    let PairRequest {
        profile,
        address,
        code,
        pem,
        remember,
    } = request;
    let _gate = writer.gate.try_write().map_err(|_| "请先暂停跟踪")?;
    let mut session = state.lock().await;
    session.check(profile.as_deref())?;
    session.available(&address)?;
    #[cfg(target_os = "android")]
    {
        android(&_app)
            .run_mobile_plugin_async::<()>("authorize", serde_json::json!({}))
            .await
            .map_err(|_| "请在系统设置中允许访问本地网络，然后重试配对")?;
    }
    let mut client = Client::pair(&address, code, &pem, |message| {
        let _ = progress.send(message);
    })
    .await?;
    client.saved = remember && cfg!(target_os = "android");
    let save = client.saved;
    session.add(client);
    if save && session.persist(&_app).await.is_err() {
        session.current_mut().unwrap().saved = false;
    }
    session.info().ok_or("未能读取设备")
}

#[tauri::command]
async fn switch_gateway(
    writer: tauri::State<'_, turn::Writer>,
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    profile: String,
    destination: String,
) -> Result<Value> {
    let _gate = writer.gate.try_write().map_err(|_| "请先暂停跟踪")?;
    let mut guard = state.lock().await;
    guard.check(Some(&profile))?;
    let mut next = guard.clone();
    next.activate(&destination)?;
    if next.current().is_some_and(|c| c.saved) {
        next.persist(&_app).await?;
    }
    *guard = next;
    guard.info().ok_or("未能读取设备")
}

#[tauri::command]
async fn disconnect(
    writer: tauri::State<'_, turn::Writer>,
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    profile: Option<String>,
) -> Result<Option<Value>> {
    let _lock = writer.gate.try_write().map_err(|_| "请先暂停跟踪")?;
    let mut guard = state.lock().await;
    guard.check(profile.as_deref())?;
    let mut next = guard.clone();
    next.remove_current();
    next.persist(&_app).await?;
    *guard = next;
    Ok(guard.info())
}

#[tauri::command]
async fn session_info(
    _app: tauri::AppHandle,
    profile: Option<String>,
    state: tauri::State<'_, Session>,
) -> Result<Option<Value>> {
    #[allow(unused_mut)]
    let mut session = state.lock().await;
    #[cfg(target_os = "android")]
    if session.current().is_none() {
        let err = "无法恢复本地凭据，请移除后重新配对";
        let record = android(&_app)
            .run_mobile_plugin_async::<Option<String>>("loadSession", serde_json::json!({}))
            .await
            .map_err(|_| err)?;
        if let Some(record) = record {
            *session = Profiles::restore(serde_json::from_str(&record).map_err(|_| err)?)?;
        }
    }
    if profile.is_some() {
        session.check(profile.as_deref())?;
    }
    Ok(session.info())
}

#[tauri::command]
async fn project_read(
    state: tauri::State<'_, Session>,
    profile: String,
    engine: connection::Engine,
    thread: String,
    request: connection::project::Query,
) -> std::result::Result<Value, Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .project(engine, thread, request)
        .await
        .map_err(connection::read_failure)
}

#[tauri::command]
async fn list_models(
    state: tauri::State<'_, Session>,
    profile: String,
    engine: connection::Engine,
) -> std::result::Result<Vec<connection::models::Model>, Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .models(engine)
        .await
        .map_err(connection::read_failure)
}

#[tauri::command]
async fn running_tasks(
    state: tauri::State<'_, Session>,
    profile: String,
    engine: connection::Engine,
) -> std::result::Result<Value, Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client.tasks(engine).await.map_err(connection::read_failure)
}

#[tauri::command]
async fn browse(
    state: tauri::State<'_, Session>,
    profile: String,
    engine: Option<String>,
    thread: Option<String>,
    cursor: Option<String>,
) -> std::result::Result<Value, Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .page(engine, thread, cursor)
        .await
        .map_err(connection::read_failure)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default();
    #[cfg(target_os = "android")]
    let builder = builder.plugin(
        tauri::plugin::Builder::<tauri::Wry>::new("android-bridge")
            .setup(|app, api| {
                use tauri::Manager;
                app.manage(api.register_android_plugin("com.tapmyagent.mobile", "AndroidBridge")?);
                Ok(())
            })
            .build(),
    );
    builder
        .manage(Session::default())
        .manage(turn::Writer::default())
        .invoke_handler(tauri::generate_handler![
            connection::codex::prompts::answer_codex,
            connection::agy::control::control_agy,
            turn::send_turn,
            turn::pause_turn,
            turn::dismiss_turn,
            copy_code,
            pair,
            browse,
            project_read,
            list_models,
            running_tasks,
            switch_gateway,
            disconnect,
            session_info
        ])
        .run(tauri::generate_context!())
        .expect("启动失败");
}
