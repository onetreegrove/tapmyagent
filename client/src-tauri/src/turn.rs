use crate::{
    connection::{self, agy, codex, Client, Engine, Operation, Result},
    Session,
};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    sync::{Arc, Weak},
};
use tauri::ipc::Channel;
use tokio::{
    sync::{watch, Mutex, RwLock},
    time::{sleep, Duration},
};

#[derive(Default)]
pub(crate) struct Writer {
    #[cfg(target_os = "android")]
    network: tokio::sync::OnceCell<()>,
    #[cfg(target_os = "android")]
    listener: std::sync::Mutex<Option<Channel<Value>>>,
    pub gate: RwLock<()>,
    writing: Mutex<()>,
    forking: Mutex<()>,
    pub(crate) queue: Mutex<()>,
    tracks: std::sync::Mutex<HashMap<(Engine, String), Weak<Track>>>,
}

// Each socket owns its reply queues. Only a new message or receipt recovery
// can hold the single durable journal. Observers never write to it.
#[derive(Default)]
pub(crate) struct Track {
    profile: String,
    pub codex: codex::prompts::Inbox,
    pub agy: agy::control::Inbox,
    pause: watch::Sender<bool>,
}

impl Writer {
    fn register(
        &self,
        profile: &str,
        engine: Engine,
        thread: &str,
    ) -> Result<(Arc<Track>, watch::Receiver<bool>)> {
        let mut tracks = self.tracks.lock().unwrap();
        tracks.retain(|_, v| v.strong_count() > 0);
        let key = (engine, thread.to_owned());
        if tracks.contains_key(&key) {
            return Err("该会话正在跟踪");
        }
        let track = Arc::new(Track {
            profile: profile.into(),
            ..Track::default()
        });
        let stop = track.pause.subscribe();
        tracks.insert(key, Arc::downgrade(&track));
        Ok((track, stop))
    }
    pub(crate) fn find(&self, profile: &str, engine: Engine, thread: &str) -> Option<Arc<Track>> {
        self.tracks
            .lock()
            .unwrap()
            .get(&(engine, thread.to_owned()))
            .and_then(Weak::upgrade)
            .filter(|track| track.profile == profile)
    }
}

// Store the operation alongside its credentials, never in web storage.
// On Android an updated record uses a fresh IV with the existing Keystore key.
async fn journal(
    _app: &tauri::AppHandle,
    state: &Session,
    pending: Option<Operation>,
) -> Result<()> {
    let mut guard = state.lock().await;
    let mut next = guard.clone();
    let client = next.current_mut().ok_or("请先配对")?;
    client.pending = pending;
    if client.saved {
        next.persist(_app).await?;
    }
    *guard = next;
    Ok(())
}

// Wake only live subscriptions on this pairing. Do not create a new
// subscription for a task that the user paused.
#[tauri::command]
pub(crate) async fn wake_tracks(
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    profile: String,
) -> Result<()> {
    let client = state.lock().await.client(&profile)?;
    writer.wake(&profile, &client);
    client.wake_focus(&profile, &writer);
    Ok(())
}

impl Writer {
    fn wake(&self, profile: &str, client: &Client) {
        client.probe();
        for track in self
            .tracks
            .lock()
            .unwrap()
            .values()
            .filter_map(Weak::upgrade)
        {
            if track.profile == profile {
                track.codex.wake.notify_waiters();
            }
        }
    }
}

// Native callback -> Rust first: a suspended WebView cannot wake a sleeping
// tracker. Only the foreground WebView may request history or restore focus.
#[tauri::command]
pub(crate) async fn watch_network(
    app: tauri::AppHandle,
    writer: tauri::State<'_, Writer>,
    events: Channel<Value>,
) -> Result<()> {
    #[cfg(target_os = "android")]
    {
        use tauri::Manager;
        *writer.listener.lock().unwrap() = Some(events);
        writer
            .network
            .get_or_try_init(|| async {
                let handle = app.clone();
                let handler = Channel::<Value>::new(move |_| {
                    let app = handle.clone();
                    tauri::async_runtime::spawn(async move {
                        let state = app.state::<Session>();
                        let guard = state.lock().await;
                        let Some((profile, client)) = guard.active_pairing() else {
                            return;
                        };
                        let writer = app.state::<Writer>();
                        writer.wake(profile, client);
                        let listener = writer.listener.lock().unwrap().clone();
                        let owner = profile.to_owned();
                        drop(guard);
                        if let Some(events) = listener {
                            let _ = events.send(json!(owner));
                        }
                    });
                    Ok(())
                });
                crate::android(&app)
                    .run_mobile_plugin_async::<()>(
                        "registerListener",
                        json!({
                            "event":"networkAvailable", "handler":handler
                        }),
                    )
                    .await
                    .map_err(|_| "无法监听系统网络切换")
            })
            .await?;
    }
    #[cfg(not(target_os = "android"))]
    let _ = (app, writer, events);
    Ok(())
}

#[tauri::command]
pub(crate) fn pause_turn(
    writer: tauri::State<'_, Writer>,
    profile: String,
    engine: Engine,
    thread: String,
) {
    if let Some(track) = writer.find(&profile, engine, &thread) {
        track.pause.send_replace(true);
    }
}

#[tauri::command]
pub(crate) async fn dismiss_turn(
    app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    profile: String,
    client_id: String,
) -> Result<()> {
    let _gate = writer.gate.try_read().map_err(|_| "正在断开")?;
    let _lock = writer.writing.try_lock().map_err(|_| "请先暂停跟踪")?;
    let guard = state.lock().await;
    guard.check(Some(&profile))?;
    if guard
        .current()
        .and_then(|c| c.pending.as_ref())
        .is_none_or(|op| op.client_id != client_id)
    {
        return Err("发送记录不匹配");
    }
    drop(guard);
    journal(&app, &state, None).await
}

#[tauri::command]
pub(crate) async fn change_thread(
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    profile: String,
    thread: String,
    change: codex::Change,
) -> std::result::Result<(), Value> {
    let _gate = writer
        .gate
        .try_read()
        .map_err(|_| connection::read_failure("正在切换网关"))?;
    // Reserve this thread against both new sends and concurrent actions,
    // without interfering with subscriptions to unrelated threads.
    let _reservation = writer
        .register(&profile, Engine::Codex, &thread)
        .map_err(connection::read_failure)?;
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .change_thread(&thread, change)
        .await
        .map_err(connection::read_failure)
}

#[tauri::command]
pub(crate) async fn codex_command(
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    profile: String,
    thread: String,
    request: codex::commands::Request,
) -> std::result::Result<Value, Value> {
    let _gate = writer
        .gate
        .try_read()
        .map_err(|_| connection::read_failure("正在切换网关"))?;
    // Reserve this thread against both new sends and concurrent actions,
    // without interfering with subscriptions to unrelated threads.
    let _reservation = writer
        .register(&profile, Engine::Codex, &thread)
        .map_err(connection::read_failure)?;
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .command(&thread, request)
        .await
        .map_err(connection::read_failure)
}

#[tauri::command]
pub(crate) async fn permission_options(
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    profile: String,
    thread: Option<String>,
) -> std::result::Result<Value, Value> {
    let _gate = writer
        .gate
        .try_read()
        .map_err(|_| connection::read_failure("正在切换网关"))?;
    let _reservation = thread
        .as_deref()
        .map(|t| writer.register(&profile, Engine::Codex, t))
        .transpose()
        .map_err(connection::read_failure)?;
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client
        .permission_options(thread.as_deref())
        .await
        .map_err(connection::read_failure)
}

#[tauri::command]
pub(crate) async fn fork_thread(
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    profile: String,
    thread: String,
    request: codex::Fork,
) -> std::result::Result<Value, Value> {
    let _gate = writer
        .gate
        .try_read()
        .map_err(|_| connection::read_failure("正在切换网关"))?;
    let _fork = writer
        .forking
        .try_lock()
        .map_err(|_| connection::read_failure("正在创建分支"))?;
    // A historical fork reads only closed turns. Keep the source's live
    // subscription intact while a newer turn is still running.
    let _reservation = request
        .latest
        .then(|| writer.register(&profile, Engine::Codex, &thread))
        .transpose()
        .map_err(connection::read_failure)?;
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    client.fork_thread(&thread, request).await.map_err(|e| {
        if e == codex::FORK_UNKNOWN {
            json!({"kind":"unknown","message":e})
        } else {
            connection::read_failure(e)
        }
    })
}

enum Link {
    Codex(codex::Link),
    Agy(agy::Link),
}

#[derive(serde::Deserialize)]
pub(crate) struct TurnRequest {
    profile: String,
    engine: Engine,
    thread: String,
    revision: Option<String>,
    observe: Option<String>,
    text: Option<String>,
    #[serde(default)]
    files: Vec<codex::media::Media>,
    #[serde(default)]
    refs: Vec<codex::resources::Resource>,
    selection: Option<connection::models::Selection>,
    permission: Option<codex::Permission>,
    create: Option<codex::NewThread>,
}

#[tauri::command]
pub(crate) async fn send_turn(
    app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    request: TurnRequest,
    events: Channel<Value>,
) -> std::result::Result<Value, Value> {
    let _lock = writer
        .gate
        .try_read()
        .map_err(|_| connection::read_failure("已有操作正在进行"))?;
    let TurnRequest {
        profile,
        engine,
        thread,
        revision,
        observe,
        text,
        files,
        refs,
        selection,
        permission,
        create,
    } = request;
    if !files.is_empty() || !refs.is_empty() {
        if refs.len() > 16 {
            return Err(connection::read_failure("最多引用 16 个资源"));
        }
        if engine != Engine::Codex || observe.is_some() || create.is_some() || text.is_none() {
            return Err(connection::read_failure(
                "仅支持向 Codex 已有会话发送附件和资源引用",
            ));
        }
        codex::media::check(&files).map_err(connection::read_failure)?;
    }
    if permission.is_some()
        && (engine != Engine::Codex || create.is_some() || observe.is_some() || text.is_none())
    {
        return Err(connection::read_failure("只能为新的 Codex 轮次指定权限"));
    }
    if selection.is_some() && (observe.is_some() || text.is_none()) {
        return Err(connection::read_failure("只能为新消息选择模型"));
    }
    let _writing = if observe.is_none() {
        Some(
            writer
                .writing
                .try_lock()
                .map_err(|_| connection::read_failure("已有消息正在发送或核对"))?,
        )
    } else {
        None
    };
    let client = state
        .lock()
        .await
        .client(&profile)
        .map_err(connection::read_failure)?;
    // Android only allows starting the opt-in foreground service while
    // visible. Protect preparation too, including the first thread creation.
    #[cfg(target_os = "android")]
    let alerts = if client.saved {
        let alerts = crate::alerts::Alerts {
            app: app.clone(),
            profile: profile.clone(),
            token: uuid::Uuid::new_v4().to_string(),
        };
        alerts.start().await;
        Some(alerts)
    } else {
        None
    };
    let (thread, fresh) = if let Some(new) = &create {
        if engine != Engine::Codex
            || !thread.is_empty()
            || observe.is_some()
            || selection.is_some()
            || revision.is_some()
            || !text.as_deref().is_some_and(Operation::valid_text)
        {
            return Err(connection::read_failure(
                "请填写有效的首条消息，最多 64 KiB",
            ));
        }
        let (id, link) = client.create_codex(new).await.map_err(|e| {
            if e == codex::CREATE_UNKNOWN {
                json!({"kind":"creationUnknown","message":e})
            } else {
                connection::read_failure(e)
            }
        })?;
        events
            .send(json!({"type":"created","thread":id}))
            .map_err(|_| json!({"kind":"creationUnknown","message":codex::CREATE_UNKNOWN}))?;
        if new.permission.is_some_and(|p| !link.matches_permission(p)) {
            return Err(
                json!({"kind":"other","created":id,"message":"新会话的实际权限与选择不符，首条消息未发送，请重新核对权限"}),
            );
        }
        (id, Some(Link::Codex(link)))
    } else {
        (thread, None)
    };
    let created = create.as_ref().map(|_| thread.clone());
    let failure = |message| {
        let mut error = connection::read_failure(message);
        if let Some(id) = &created {
            error["created"] = json!(id);
        }
        error
    };
    let (track, mut stop) = writer
        .register(&profile, engine, &thread)
        .map_err(failure)?;
    #[cfg(target_os = "android")]
    if let Some(alerts) = alerts {
        let _ = track.codex.alerts.set(alerts);
    }
    // Explicitly follow an existing desktop turn. Never journal this as a
    // submitted message or enter the turn/start path.
    if let Some(turn) = observe {
        if client
            .pending
            .as_ref()
            .is_some_and(|p| p.engine == engine && p.thread == thread)
            || text.is_some()
            || turn.is_empty()
            || thread.is_empty()
        {
            return Err(connection::read_failure("无法接入该轮次"));
        }
        let mut op = Operation {
            engine,
            thread,
            attachment_count: 0,
            text: String::new(),
            turn_id: Some(turn),
            client_id: String::new(),
            revision: None,
            selection: None,
        };
        let page = tokio::select! {
            r=drive(&app,&state,&client,&track,&mut op,None,&events)=>r.map_err(connection::read_failure)?,
            _=stop.changed()=>return Err(connection::read_failure("已暂停跟踪，桌面任务仍可能继续")),
        };
        return Ok(json!({"page":connection::timeline_page(page),"turn":op.turn_id}));
    }
    let mut op = match (text, client.pending.clone()) {
        (Some(text), None) => if files.is_empty() && refs.is_empty() {
            Operation::new(engine, thread, text)
        } else {
            Operation::compose(engine, thread, text, files.len() + refs.len())
        }
        .map_err(connection::read_failure)?,
        (None, Some(op)) if op.engine == engine && op.thread == thread => op,
        _ => return Err(connection::read_failure("请先核对上次发送的结果")),
    };
    let mut link = fresh;
    if client.pending.is_none() && link.is_none() {
        op.selection = selection;
        let opened = tokio::select! {
            result=async {
                match engine {
                    Engine::Codex => {
                        client.prepare_send(&op,files,refs,permission).await.map(Link::Codex)
                    },
                    Engine::Agy => client.agy_prepare(&mut op, revision.as_deref()).await.map(Link::Agy),
                }
            }=>result.map_err(connection::read_failure)?,
            _=stop.changed()=>return Err(connection::read_failure("已取消发送")),
        };
        link = Some(opened);
    }
    if link.is_some() {
        journal(&app, &state, Some(op.clone()))
            .await
            .map_err(failure)?;
    }
    let _ = events.send(json!({"type":"record","clientId":op.client_id}));
    let result = tokio::select! {
        result=drive(&app,&state,&client,&track,&mut op,link,&events)=>result,
        _=stop.changed()=>Err("已暂停跟踪，桌面任务可能仍在继续")
    };
    match result {
        Ok(page) => {
            journal(&app, &state, None).await.map_err(failure)?;
            Ok(json!({"page":connection::timeline_page(page),"turn":op.turn_id,"created":created}))
        }
        Err(message) => Err(failure(message)),
    }
}

async fn drive(
    app: &tauri::AppHandle,
    state: &Session,
    client: &Client,
    track: &Track,
    op: &mut Operation,
    link: Option<Link>,
    events: &Channel<Value>,
) -> Result<Value> {
    // Only a freshly prepared link can submit. Every retry below is read-only.
    let inbox = &track.codex;
    let mut run = track.agy.run();
    let first = match link {
        Some(Link::Agy(mut link)) => link.submit(op, events, &mut run).await,
        Some(Link::Codex(mut link)) => match link.start(op).await {
            Ok(()) => {
                journal(app, state, Some(op.clone())).await?;
                let result = link.follow(op, events, false, inbox).await;
                if let Ok(page) = &result {
                    client.retain_codex(op, link, page);
                }
                result
            }
            Err(codex::STALE) => {
                journal(app, state, None).await?;
                return Err(codex::STALE);
            }
            Err(connection::REJECTED) => {
                journal(app, state, None).await?;
                return Err("Codex 拒绝发送，请检查会话状态");
            }
            Err(e) => Err(e),
        },
        None => recover(client, op, events, inbox, &mut run).await,
    };
    let mut result = first;
    for (attempt, seconds) in [1, 3, 8, 15, 30, 30, 30].into_iter().enumerate() {
        let Err(e) = result else { break };
        if !retry_tracking(e, attempt) {
            break;
        }
        let _ = events.send(json!({"type":"reconnecting","delay":seconds}));
        tokio::select! {
            _ = sleep(Duration::from_secs(seconds)) => (),
            _ = inbox.wake.notified() => (),
        }
        result = recover(client, op, events, inbox, &mut run).await;
    }
    if !op.client_id.is_empty()
        && matches!(
            result,
            Err(agy::CONFLICT | agy::BUSY | agy::OFFLINE | agy::CANCELLED)
        )
    {
        journal(app, state, None).await?;
    }
    #[cfg(target_os = "android")]
    if let (Some(alerts), Ok(page)) = (inbox.alerts.get(), &result) {
        if let Some(kind) = crate::alerts::outcome(op, page) {
            alerts.post(op, kind, &Value::Null).await;
        }
    }
    result
}

fn retry_tracking(error: &str, attempt: usize) -> bool {
    connection::read_failure(error)["kind"] == "transient"
        || (error == codex::UNKNOWN && attempt < 3)
}

async fn recover(
    client: &Client,
    op: &mut Operation,
    events: &Channel<Value>,
    inbox: &codex::prompts::Inbox,
    run: &mut agy::control::Run<'_>,
) -> Result<Value> {
    if op.engine == Engine::Agy {
        return client.agy_recover(op, events, run).await;
    }
    client
        .attach(op, false)
        .await?
        .follow(op, events, true, inbox)
        .await
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_transport_errors_get_extended_tracking_retries() {
        assert!(retry_tracking(codex::UNKNOWN, 2));
        assert!(!retry_tracking(codex::UNKNOWN, 3));
        assert!(retry_tracking("连接中断", 6));
        assert!(!retry_tracking(connection::REJECTED, 0));
        assert!(!retry_tracking(agy::CONFLICT, 0));
    }
    #[test]
    fn routes_and_pause_are_scoped_to_pairing_engine_and_thread() {
        let writer = Writer::default();
        let (one, mut stop_one) = writer.register("first", Engine::Codex, "a").unwrap();
        let (two, stop_two) = writer.register("first", Engine::Codex, "b").unwrap();
        let (agy, stop_agy) = writer.register("first", Engine::Agy, "a").unwrap();
        assert!(writer.register("first", Engine::Codex, "a").is_err());
        assert!(Arc::ptr_eq(
            &writer.find("first", Engine::Codex, "b").unwrap(),
            &two
        ));
        assert!(Arc::ptr_eq(
            &writer.find("first", Engine::Agy, "a").unwrap(),
            &agy
        ));
        writer
            .find("first", Engine::Codex, "a")
            .unwrap()
            .pause
            .send_replace(true);
        assert!(*stop_one.borrow_and_update());
        assert!(!stop_two.has_changed().unwrap());
        assert!(!stop_agy.has_changed().unwrap());
        drop(one);
        assert!(writer.find("first", Engine::Codex, "a").is_none());
        let (_new, fresh) = writer.register("second", Engine::Codex, "a").unwrap();
        assert!(writer.find("first", Engine::Codex, "a").is_none());
        assert!(writer.find("second", Engine::Codex, "a").is_some());
        assert!(!*fresh.borrow());
    }
}
