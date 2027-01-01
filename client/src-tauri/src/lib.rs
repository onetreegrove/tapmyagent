mod alerts;
mod connection;
#[cfg(any(target_os = "android", test))]
#[path = "../../../updates/feed.rs"]
mod feed;
mod local;
mod turn;
mod updates;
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
async fn open_web(_app: tauri::AppHandle, href: String) -> Result<()> {
    let url = url::Url::parse(&href).map_err(|_| "无效的网页链接")?;
    if !matches!(url.scheme(), "http" | "https")
        || url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || href.len() > 4096
    {
        return Err("只支持普通网页链接");
    }
    #[cfg(target_os = "android")]
    return android(&_app)
        .run_mobile_plugin_async::<()>("openWeb", serde_json::json!({"url":url.as_str()}))
        .await
        .map_err(|_| "没有可用的浏览器");
    #[cfg(not(target_os = "android"))]
    Err("请复制链接到浏览器打开")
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
    proxy: Option<String>,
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
        proxy,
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
    let proxy = session.resolve_proxy(proxy.as_deref())?;
    let mut client = Client::pair_via(&address, code, &pem, proxy, |message| {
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
    #[cfg(target_os = "android")]
    if let Some(id) = profile.as_deref() {
        alerts::disable(&_app, id).await?;
        local::remove(&_app, id).await?;
    }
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
async fn pick_images(
    app: tauri::AppHandle,
    stream: tauri::ipc::Channel<Value>,
    slots: u32,
    budget: u32,
) -> Result<i32> {
    if !(1..=8).contains(&slots) || budget > 40 << 20 {
        return Err("附件数量或大小超出限制");
    }
    #[cfg(target_os = "android")]
    {
        static PICKER: Mutex<()> = Mutex::const_new(());
        let _guard = PICKER.try_lock().map_err(|_| "请先完成上一次选图")?;
        android(&app)
            .run_mobile_plugin_async(
                "pickImages",
                serde_json::json!({"stream":stream,"slots":slots,"budget":budget}),
            )
            .await
            .map_err(|_| "无法读取图片，请先将图片保存到手机，再从系统文件中选择")
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (app, stream);
        Err("仅支持 Android")
    }
}

#[tauri::command]
async fn download_file(
    app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    request: Value,
    progress: tauri::ipc::Channel<Value>,
) -> std::result::Result<Value, Value> {
    #[cfg(target_os = "android")]
    {
        let req = serde_json::from_value(request)
            .map_err(|_| connection::read_failure("文件请求无效"))?;
        connection::download::save(app, &state, req, progress).await
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (app, state, request, progress);
        Err(connection::read_failure("仅支持 Android 下载"))
    }
}

#[tauri::command]
async fn share_file(
    _app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    profile: String,
    engine: connection::Engine,
    thread: String,
    path: String,
    data: String,
) -> std::result::Result<(), Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    let file = client
        .project(engine, thread, connection::project::Query::File { path })
        .await
        .map_err(connection::read_failure)?;
    if file["data"] != data {
        return Err(connection::read_failure(
            "文件内容已变化，请重新预览后再分享",
        ));
    }
    let session = state.lock().await;
    session
        .check(Some(&profile))
        .map_err(connection::read_failure)?;
    #[cfg(target_os = "android")]
    return android(&_app)
        .run_mobile_plugin_async::<()>("shareFile", file)
        .await
        .map_err(|_| connection::read_failure("无法打开系统分享"));
    #[cfg(not(target_os = "android"))]
    Err(connection::read_failure("仅支持 Android 分享"))
}

#[tauri::command]
async fn thread_directory(
    state: tauri::State<'_, Session>,
    profile: String,
    request: connection::directory::Directory,
) -> std::result::Result<Value, Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .directory(request)
        .await
        .map_err(connection::read_failure)
}

#[tauri::command]
async fn codex_projects(
    state: tauri::State<'_, Session>,
    profile: String,
) -> std::result::Result<Vec<Value>, Value> {
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .codex_projects()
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
async fn fork_source(
    state: tauri::State<'_, Session>,
    profile: String,
    thread: String,
) -> Result<Option<String>> {
    let client = state.lock().await.client(&profile)?;
    client.fork_source(&thread).await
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
    let history = thread.is_some();
    let page = client
        .page(engine, thread, cursor)
        .await
        .map_err(connection::read_failure)?;
    Ok(if history {
        connection::timeline_page(page)
    } else {
        page
    })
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
        .manage(connection::search::Searches::default())
        .manage(turn::Writer::default())
        .invoke_handler(tauri::generate_handler![
            connection::codex::prompts::answer_codex,
            connection::agy::control::control_agy,
            turn::send_turn,
            turn::wake_tracks,
            turn::watch_network,
            connection::codex::focus::focus_codex,
            turn::pause_turn,
            turn::dismiss_turn,
            updates::app_update,
            open_web,
            copy_code,
            pair,
            browse,
            connection::codex::resources::input_resources,
            connection::account::account_action,
            connection::plugins::plugin_action,
            project_read,
            download_file,
            pick_images,
            share_file,
            connection::search::search_threads,
            connection::search::stop_search,
            thread_directory,
            turn::change_thread,
            turn::codex_command,
            connection::codex::queue::thread_queue,
            turn::permission_options,
            turn::fork_thread,
            fork_source,
            codex_projects,
            list_models,
            running_tasks,
            switch_gateway,
            disconnect,
            alerts::alert_settings,
            alerts::take_alert,
            connection::tasks::alert_thread,
            local::local_data,
            connection::profiles::proxy_settings,
            connection::diagnostics::diagnose_gateway,
            session_info
        ])
        .run(tauri::generate_context!())
        .expect("启动失败");
}
