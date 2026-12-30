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
    pub gate: RwLock<()>,
    writing: Mutex<()>,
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
    selection: Option<connection::models::Selection>,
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
        selection,
    } = request;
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
    let (track, mut stop) = writer
        .register(&profile, engine, &thread)
        .map_err(connection::read_failure)?;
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
        return Ok(json!({"page":page,"turn":op.turn_id}));
    }
    let mut op = match (text, client.pending.clone()) {
        (Some(text), None) => {
            Operation::new(engine, thread, text).map_err(connection::read_failure)?
        }
        (None, Some(op)) if op.engine == engine && op.thread == thread => op,
        _ => return Err(connection::read_failure("请先核对上次发送的结果")),
    };
    let mut link = None;
    if client.pending.is_none() {
        op.selection = selection;
        let opened = tokio::select! {
            result=async {
                match engine {
                    Engine::Codex => client.attach(&op,true).await.map(Link::Codex),
                    Engine::Agy => client.agy_prepare(&mut op, revision.as_deref()).await.map(Link::Agy),
                }
            }=>result.map_err(connection::read_failure)?,
            _=stop.changed()=>return Err(connection::read_failure("已取消发送")),
        };
        journal(&app, &state, Some(op.clone()))
            .await
            .map_err(connection::read_failure)?;
        link = Some(opened);
    }
    let _ = events.send(json!({"type":"record","clientId":op.client_id}));
    let result = tokio::select! {
        result=drive(&app,&state,&client,&track,&mut op,link,&events)=>result,
        _=stop.changed()=>Err("已暂停跟踪，桌面任务可能仍在继续")
    };
    match result {
        Ok(page) => {
            journal(&app, &state, None)
                .await
                .map_err(connection::read_failure)?;
            Ok(json!({"page":page,"turn":op.turn_id}))
        }
        Err(message) => Err(connection::read_failure(message)),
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
                link.follow(op, events, false, inbox).await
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
    for seconds in [1, 3, 8] {
        let Err(e) = result else { break };
        if connection::read_failure(e)["kind"] != "transient" && e != connection::codex::UNKNOWN {
            break;
        }
        let _ = events.send(json!({"type":"reconnecting","delay":seconds}));
        sleep(Duration::from_secs(seconds)).await;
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
    result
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
