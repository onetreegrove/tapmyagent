// One queue per subscribed socket. Only the socket owner knows the Hook key.
use super::*;
use std::sync::Mutex;
use tokio::sync::{mpsc, oneshot};

const STALE: &str = "本轮操作已失效，请核对会话";
const UNKNOWN_CONTROL: &str = "操作结果未知，请核对 Mac，不会自动重发";

#[derive(Default)]
pub(crate) struct Inbox(Mutex<Option<mpsc::Sender<Request>>>);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Control {
    thread: String,
    turn: String,
    key: String,
    action: String,
    text: Option<String>,
}

pub(super) struct Request {
    control: Control,
    done: oneshot::Sender<Result<&'static str>>,
}

// Keep only acknowledged instructions in memory across transport retries.
// The delivery journal always refers to the original message.
pub(crate) struct Run<'a> {
    inbox: &'a Inbox,
    pub(super) offered: Vec<String>,
}
impl Inbox {
    pub(crate) fn run(&self) -> Run<'_> {
        Run {
            inbox: self,
            offered: vec![],
        }
    }
}
impl Run<'_> {
    pub(super) fn subscribe(&self) -> mpsc::Receiver<Request> {
        let (tx, rx) = mpsc::channel(1);
        *self.inbox.0.lock().unwrap() = Some(tx);
        rx
    }
}

#[tauri::command]
pub(crate) async fn control_agy(
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: String,
    control: Control,
) -> Result<&'static str> {
    let (done, rx) = oneshot::channel();
    let track = writer
        .find(&profile, Engine::Agy, &control.thread)
        .ok_or(STALE)?;
    track
        .agy
        .0
        .lock()
        .unwrap()
        .as_ref()
        .ok_or(STALE)?
        .try_send(Request { control, done })
        .map_err(|_| STALE)?;
    rx.await.unwrap_or(Ok(UNKNOWN_CONTROL))
}

pub(super) fn hook(s: &Value) -> Option<&str> {
    let live = &s["desktopLive"];
    let latest = &s["initialTurnsPage"]["data"][0];
    if s["thread"]["status"]["type"] != "active"
        || s["desktopQueue"] != true
        || s["historyPartial"] == true
        || live["waiting"] == true
        || live["phase"] == "Stop"
        || latest["status"] != "inProgress"
    {
        return None;
    }
    live["key"]
        .as_str()
        .filter(|s| !s.is_empty() && s.len() <= 128)
}

#[derive(Default)]
pub(super) struct Slot {
    hook: Option<String>,
    ticket: Option<String>,
}

impl Slot {
    pub(super) fn refresh(&mut self, key: Option<&str>) -> Option<&str> {
        if self.hook.as_deref() != key {
            self.hook = key.map(String::from);
            self.ticket = key.map(|_| uuid::Uuid::new_v4().to_string());
        }
        self.ticket.as_deref()
    }

    fn take(&mut self, op: &Operation, control: Control) -> Result<Value> {
        if self.ticket.as_ref() != Some(&control.key)
            || control.thread != op.thread
            || Some(&control.turn) != op.turn_id.as_ref()
        {
            return Err(STALE);
        }
        let mut body = json!({"threadId":op.thread, "key":self.hook, "action":control.action});
        match (control.action.as_str(), control.text) {
            ("stop", None) => (),
            ("steer", Some(text))
                if !text.is_empty()
                    && text.len() <= 8192
                    && text.trim() == text
                    && !text.contains('\0') =>
            {
                body["text"] = json!(text)
            }
            _ => return Err("追加指令须为 1 至 8192 字节的纯文本"),
        }
        self.ticket = None;
        Ok(body)
    }

    pub(super) async fn send(
        &mut self,
        link: &mut Link,
        op: &Operation,
        req: Request,
        run: &mut Run<'_>,
    ) -> Result<()> {
        let Request { control, done } = req;
        let body = match self.take(op, control) {
            Ok(body) => body,
            Err(e) => {
                let _ = done.send(Err(e));
                return Ok(());
            }
        };
        let instruction = body["text"].as_str().map(str::to_owned);
        // The gateway waits up to 45 s for a compatible invocation boundary.
        link.seq += 1;
        let result = timeout(
            Duration::from_secs(50),
            rpc(&mut link.ws, link.seq, "desktop/control", body),
        )
        .await
        .map_err(|_| TIMEOUT)?;
        let message = match result {
            Ok(v) if v["status"] == "offered" => {
                if let Some(text) = instruction {
                    run.offered.push(text);
                    "追加指令已转交，请核对后续回复"
                } else {
                    "停止请求已转交，实际结果以 AGY 状态为准"
                }
            }
            Ok(v) if v["status"] == "expired" => "本轮操作已过期，未转交",
            Err(REJECTED) => "网关拒绝了本轮操作，请核对当前任务",
            Err(e) => return Err(e),
            _ => UNKNOWN_CONTROL,
        };
        let _ = done.send(Ok(message));
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ticket_is_local_single_use_and_bound_to_the_original_run() {
        let mut slot = Slot::default();
        let ticket = slot.refresh(Some("hook")).unwrap().to_string();
        assert_ne!(ticket, "hook");
        let mut op = Operation::new(Engine::Agy, "a".into(), "start".into()).unwrap();
        op.turn_id = Some("turn-3".into());
        let request = |action: &str, text: Option<String>| Control {
            key: ticket.clone(),
            thread: "a".into(),
            turn: "turn-3".into(),
            action: action.into(),
            text,
        };
        let stop = || request("stop", None);
        assert!(slot
            .take(
                &op,
                Control {
                    thread: "b".into(),
                    ..stop()
                }
            )
            .is_err());
        assert!(slot
            .take(
                &op,
                Control {
                    turn: "turn-4".into(),
                    ..stop()
                }
            )
            .is_err());
        assert!(slot.take(&op, request("stop", Some("x".into()))).is_err());
        assert!(slot.take(&op, request("submit", None)).is_err());
        for text in ["".into(), " x".into(), "a\0b".into(), "汉".repeat(2731)] {
            assert!(slot.take(&op, request("steer", Some(text))).is_err());
        }
        let body = slot.take(&op, stop()).unwrap();
        assert_eq!(body, json!({"threadId":"a","key":"hook","action":"stop"}));
        assert!(slot.refresh(Some("hook")).is_none());
        assert!(slot.take(&op, stop()).is_err());
        let key = slot.refresh(Some("next")).unwrap().to_owned();
        assert!(slot.take(&op, stop()).is_err());
        let body = slot
            .take(
                &op,
                Control {
                    key,
                    ..request("steer", Some("a".repeat(8192)))
                },
            )
            .unwrap();
        assert_eq!(body["text"].as_str().unwrap().len(), 8192);
        assert_eq!(body["key"], "next");
        let mut reconnect = Slot::default();
        assert_ne!(reconnect.refresh(Some("hook")), Some(ticket.as_str()));
    }
}
