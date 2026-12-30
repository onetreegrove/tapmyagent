use crate::{
    connection::{self, codex::Operation, Client, Result},
    Session,
};
use serde_json::{json, Value};
use tauri::ipc::Channel;
use tokio::{
    sync::{watch, Mutex},
    time::{sleep, Duration},
};

#[derive(Default)]
pub(crate) struct Writer {
    pub gate: Mutex<()>,
    pause: watch::Sender<bool>,
}

// Store the operation alongside its credentials, never in web storage.
// On Android an updated record uses a fresh IV with the existing Keystore key.
async fn journal(
    _app: &tauri::AppHandle,
    state: &Session,
    pending: Option<Operation>,
) -> Result<()> {
    let mut guard = state.lock().await;
    let client = guard.as_mut().ok_or("请先配对")?;
    #[cfg(target_os = "android")]
    if client.saved {
        let mut record = client.credentials(&client.pem);
        record["pending"] = json!(pending);
        crate::android(_app)
            .run_mobile_plugin_async::<()>("saveSession", record)
            .await
            .map_err(|_| "无法保存发送记录，请先核对原会话")?;
    }
    client.pending = pending;
    Ok(())
}

#[tauri::command]
pub(crate) fn pause_turn(writer: tauri::State<'_, Writer>) {
    writer.pause.send_replace(true);
}

#[tauri::command]
pub(crate) async fn dismiss_turn(
    app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    client_id: String,
) -> Result<()> {
    let _lock = writer.gate.try_lock().map_err(|_| "请先暂停跟踪")?;
    if state
        .lock()
        .await
        .as_ref()
        .and_then(|c| c.pending.as_ref())
        .is_none_or(|op| op.client_id != client_id)
    {
        return Err("发送记录不匹配");
    }
    journal(&app, &state, None).await
}

#[tauri::command]
pub(crate) async fn codex_turn(
    app: tauri::AppHandle,
    state: tauri::State<'_, Session>,
    writer: tauri::State<'_, Writer>,
    thread: String,
    text: Option<String>,
    events: Channel<Value>,
) -> std::result::Result<Value, Value> {
    let _lock = writer
        .gate
        .try_lock()
        .map_err(|_| connection::read_failure("已有操作正在进行"))?;
    let mut stop = writer.pause.subscribe();
    let client = state
        .lock()
        .await
        .clone()
        .ok_or_else(|| connection::read_failure("请先配对"))?;
    let mut op = match (text, client.pending.clone()) {
        (Some(text), None) => Operation::new(thread, text).map_err(connection::read_failure)?,
        (None, Some(op)) if op.thread == thread => op,
        _ => return Err(connection::read_failure("请先核对上次发送的结果")),
    };
    let mut link = None;
    if client.pending.is_none() {
        let opened = tokio::select! {
            result=client.attach(&op,true)=>result.map_err(connection::read_failure)?,
            _=stop.changed()=>return Err(connection::read_failure("已取消发送")),
        };
        journal(&app, &state, Some(op.clone()))
            .await
            .map_err(connection::read_failure)?;
        link = Some(opened);
    }
    let _ = events.send(json!({"type":"record","clientId":op.client_id}));
    let result = tokio::select! {
        result=drive(&app,&state,&client,&mut op,link,&events)=>result,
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
    op: &mut Operation,
    link: Option<connection::codex::Link>,
    events: &Channel<Value>,
) -> Result<Value> {
    let first = if let Some(mut link) = link {
        // The only send site. After this boundary every retry is read-only.
        match link.start(op).await {
            Ok(()) => {
                journal(app, state, Some(op.clone())).await?;
                link.follow(op, events, false).await
            }
            Err(connection::REJECTED) => {
                journal(app, state, None).await?;
                return Err("Codex 拒绝发送，请检查会话状态");
            }
            Err(e) => Err(e),
        }
    } else {
        recover(client, op, events).await
    };
    let mut result = first;
    for seconds in [1, 3, 8] {
        let Err(e) = result else { break };
        if connection::read_failure(e)["kind"] != "transient" && e != connection::codex::UNKNOWN {
            break;
        }
        let _ = events.send(json!({"type":"reconnecting","delay":seconds}));
        sleep(Duration::from_secs(seconds)).await;
        result = recover(client, op, events).await;
    }
    result
}

async fn recover(client: &Client, op: &mut Operation, events: &Channel<Value>) -> Result<Value> {
    client
        .attach(op, false)
        .await?
        .follow(op, events, true)
        .await
}
