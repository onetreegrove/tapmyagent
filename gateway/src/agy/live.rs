use super::*;
use std::collections::VecDeque;
use tokio::sync::oneshot;
const LIFETIME: Duration = Duration::from_secs(120);
const CONTROL: Duration = Duration::from_secs(45);
fn key() -> String {
    Uuid::new_v4().to_string()
}

#[derive(Clone)]
struct Event {
    id: String,
    root: String,
    phase: String,
    num: Option<u64>,
    tool: Option<String>,
    reason: Option<String>,
    idle: bool,
}
impl Event {
    fn parse(v: Value) -> Option<Self> {
        let id = v["id"].as_str().filter(|id| valid_id(id))?.to_owned();
        let root = v["root"].as_str().filter(|id| valid_id(id))?.to_owned();
        let phase = v["event"].as_str()?.to_owned();
        let label = |field: &str| {
            v[field]
                .as_str()
                .filter(|s| {
                    (1..=96).contains(&s.len())
                        && s.bytes()
                            .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
                })
                .map(str::to_owned)
        };
        let mut event = Self {
            id,
            root,
            phase,
            num: None,
            tool: None,
            reason: None,
            idle: false,
        };
        match event.phase.as_str() {
            "SessionStart" => {}
            "PreInvocation" | "PostInvocation" => {
                event.num = Some(v["num"].as_u64().filter(|n| *n <= 9007199254740991)?)
            }
            "PreToolUse" | "PostToolUse" => event.tool = label("tool"),
            "Stop" => {
                event.reason = label("reason");
                event.idle = v["idle"] == true;
            }
            _ => return None,
        }
        Some(event)
    }
    fn title(&self) -> String {
        let mut parts = Vec::new();
        if self.id != self.root {
            parts.push("子代理")
        }
        parts.push(match self.phase.as_str() {
            "SessionStart" => "会话启动",
            "PreInvocation" => "模型调用开始",
            "PostInvocation" => "模型调用结束",
            "PreToolUse" => "工具调用开始",
            "PostToolUse" => "工具返回",
            _ => "执行结束",
        });
        if let Some(label) = self.tool.as_ref().or(self.reason.as_ref()) {
            parts.push(label)
        }
        parts.join(" · ")
    }
}
struct Pending {
    peer: u64,
    token_hash: String,
    turn: String,
    until: Instant,
    text: Option<String>,
    done: oneshot::Sender<()>,
}
struct Run {
    at: Instant,
    seq: u64,
    event: Event,
    num: Option<u64>,
    key: Option<String>,
    pending: Option<Pending>,
    terminating: Option<String>,
}
impl Run {
    fn expire(&mut self) {
        if self.pending.take().is_some() && self.num.is_some() {
            self.key = Some(key());
        }
    }
    fn active(&mut self) -> bool {
        if self
            .pending
            .as_ref()
            .is_some_and(|p| p.done.is_closed() || p.until <= Instant::now())
        {
            self.expire()
        }
        self.at.elapsed() <= LIFETIME
    }
}
#[derive(Default)]
pub(super) struct Live {
    runs: HashMap<String, Run>,
    seq: u64,
    recent: VecDeque<(Instant, String, Event)>,
}
impl Live {
    pub(super) fn clear(&mut self) {
        self.runs.clear();
        self.recent.clear();
    }
    pub(super) fn forget(&mut self, peer: u64, id: Option<&str>) {
        for (name, run) in &mut self.runs {
            if id.is_none_or(|id| id == name)
                && run.pending.as_ref().is_some_and(|p| p.peer == peer)
            {
                run.expire()
            }
        }
    }
    pub(super) fn snapshot(&mut self, id: &str, active: bool) -> Option<Value> {
        let run = self.runs.get_mut(id)?;
        if !run.active() || (!active && run.event.phase != "Stop") {
            return None;
        }
        let e = &run.event;
        let mut v = json!({"seq":run.seq,"phase":e.phase,"fullyIdle":e.idle,"waiting":run.pending.is_some()});
        if let Some(tool) = &e.tool {
            v["tool"] = json!(tool)
        }
        if let Some(reason) = &e.reason {
            v["reason"] = json!(reason)
        }
        if active
            && run.pending.is_none()
            && let Some(key) = &run.key
        {
            v["key"] = json!(key)
        }
        Some(v)
    }
    pub(super) fn history(&self, id: &str) -> Vec<Value> {
        self.recent
            .iter()
            .rev()
            .filter(|(at, _, e)| e.root == id && at.elapsed() < Duration::from_secs(1800))
            .take(60)
            .map(|(_, time, e)| {
                let detail = match e.num {
                    Some(n) => format!("{time} · 第 {} 次调用", n + 1),
                    None => time.clone(),
                };
                json!({"detail":detail,"title":e.title()})
            })
            .collect()
    }
    fn accept(
        &mut self,
        e: Event,
        allowed: impl FnOnce(&Pending) -> bool,
        stopped: impl FnOnce(&str),
    ) -> Value {
        let now = Instant::now();
        if self.recent.len() >= 512 {
            self.recent.pop_front();
        }
        self.recent.push_back((
            now,
            chrono::Local::now().format("%H:%M:%S").to_string(),
            e.clone(),
        ));
        let top = e.id == e.root;
        if self.runs.get_mut(&e.id).is_some_and(|run| !run.active()) {
            self.runs.remove(&e.id);
        }
        if top
            && e.phase == "Stop"
            && e.reason.as_deref() == Some("TERMINAL_CUSTOM_HOOK")
            && let Some(turn) = self.runs.get(&e.id).and_then(|r| r.terminating.as_deref())
        {
            stopped(turn);
        }
        let pre = e.phase == "PreInvocation";
        if matches!(e.phase.as_str(), "Stop" | "SessionStart") || (pre && e.num == Some(0)) {
            self.runs.remove(&e.id);
        }
        if self.runs.len() >= 256
            && !self.runs.contains_key(&e.id)
            && let Some(old) = self
                .runs
                .iter()
                .min_by_key(|(_, r)| r.at)
                .map(|(k, _)| k.clone())
        {
            self.runs.remove(&old);
        }
        self.seq += 1;
        let run = self.runs.entry(e.id.clone()).or_insert_with(|| Run {
            at: now,
            seq: 0,
            event: e.clone(),
            num: None,
            key: None,
            pending: None,
            terminating: None,
        });
        run.at = now;
        run.seq = self.seq;
        run.event = e.clone();
        if !top {
            run.expire();
            run.num = None;
            run.key = None;
            return json!({});
        }
        if !pre && e.phase != "PostInvocation" {
            return json!({});
        }
        run.terminating = None;
        let contiguous = run.num.is_some_and(|n| Some(n + u64::from(pre)) == e.num);
        run.num = e.num;
        if !contiguous {
            run.expire();
            run.key = Some(key());
            return json!({});
        }
        if !pre && run.pending.as_ref().is_some_and(|p| p.text.is_some()) {
            return json!({});
        }
        let Some(p) = run.pending.take() else {
            return json!({});
        };
        run.key = Some(key());
        if !allowed(&p) || Instant::now() >= p.until || p.done.send(()).is_err() {
            return json!({});
        }
        if let Some(text) = p.text {
            return json!({"injectSteps":[{"userMessage":text}]});
        }
        run.terminating = Some(p.turn);
        run.key = None;
        run.num = None;
        json!({"terminationBehavior":"terminate"})
    }
}
impl Agy {
    pub(super) async fn control(&self, peer: u64, token_hash: String, p: Value) -> Result<Value> {
        let this = self.clone();
        let rx = spawn_blocking(move || {
            let id = p["threadId"].as_str().context("本轮已变化，请刷新")?;
            ensure!(
                this.device(&token_hash)?.1 && this.enabled(),
                "需要操作权限和已订阅的桌面会话"
            );
            let text = match p["action"].as_str() {
                Some("steer") => Some(
                    p["text"]
                        .as_str()
                        .filter(|s| valid_message(s))
                        .context("无效的本轮操作")?
                        .to_string(),
                ),
                Some("stop") if p.get("text").is_none() => None,
                _ => bail!("无效的本轮操作"),
            };
            let turn = this.0.desktop.active_turn(id)?.context("桌面任务已变化")?;
            let sessions = this.0.sessions.lock().unwrap();
            ensure!(
                sessions
                    .get(&peer)
                    .is_some_and(|s| s.operator && s.watch.contains_key(id)),
                "需要操作权限和已订阅的桌面会话"
            );
            let mut live = this.0.live.lock().unwrap();
            let run = live.runs.get_mut(id).context("本轮已变化，请刷新")?;
            ensure!(
                run.active()
                    && run.pending.is_none()
                    && run.key.is_some()
                    && run.key.as_deref() == p["key"].as_str(),
                "本轮已变化，请刷新"
            );
            let (done, rx) = oneshot::channel();
            run.key = None;
            run.pending = Some(Pending {
                peer,
                token_hash,
                turn,
                until: Instant::now() + CONTROL,
                text,
                done,
            });
            this.0.changed.notify_one();
            if this.0.desktop.simulated {
                println!("control-waiting")
            }
            Ok::<_, anyhow::Error>(rx)
        })
        .await??;
        let offered = matches!(tokio::time::timeout(CONTROL, rx).await, Ok(Ok(())));
        self.0.changed.notify_one();
        Ok(json!({"status":if offered{"offered"}else{"expired"}}))
    }
    pub(super) fn accept(&self, frame: Value) -> Value {
        let Some(event) = Event::parse(frame) else {
            return json!({});
        };
        let id = event.id.clone();
        self.0.live.lock().unwrap().accept(
            event,
            |p| {
                self.enabled()
                    && self
                        .0
                        .desktop
                        .active_turn(&id)
                        .is_ok_and(|v| v.as_ref() == Some(&p.turn))
                    && self.device(&p.token_hash).is_ok_and(|v| v.1)
            },
            |turn| {
                let _ = self.0.desktop.record_stop(&id, turn);
            },
        )
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn event(phase: &str, n: u64) -> Event {
        Event::parse(json!({"id":"one","root":"one","event":phase,"num":n,"raw":"not visible"}))
            .unwrap()
    }
    fn pending(live: &mut Live, text: Option<String>) -> oneshot::Receiver<()> {
        live.accept(event("PreInvocation", 0), |_| true, |_| {});
        let (done, rx) = oneshot::channel();
        let run = live.runs.get_mut("one").unwrap();
        run.key = None;
        run.pending = Some(Pending {
            peer: 2,
            token_hash: String::new(),
            turn: "one".into(),
            text,
            until: Instant::now() + CONTROL,
            done,
        });
        rx
    }
    #[test]
    fn one_shot_steer() {
        let mut live = Live::default();
        let mut rx = pending(&mut live, Some("补充".into()));
        assert_eq!(
            live.accept(event("PostInvocation", 0), |_| true, |_| {}),
            json!({})
        );
        assert_eq!(
            live.accept(event("PreInvocation", 1), |_| true, |_| {}),
            json!({"injectSteps":[{"userMessage":"补充"}]})
        );
        assert!(rx.try_recv().is_ok());
        assert_eq!(
            live.accept(event("PreInvocation", 1), |_| true, |_| {}),
            json!({})
        );
        assert!(
            !json!(live.history("one"))
                .to_string()
                .contains("not visible")
        );
    }
    #[test]
    fn expire_on_discontinuity_disconnect_or_revoke() {
        for n in 0..4 {
            let mut l = Live::default();
            let mut rx = pending(&mut l, None);
            if n == 1 {
                l.forget(2, None)
            }
            assert_eq!(
                l.accept(
                    event("PreInvocation", if n == 3 { 1 } else { n }),
                    |_| n != 3,
                    |_| {}
                ),
                json!({})
            );
            assert_eq!(rx.try_recv(), Err(oneshot::error::TryRecvError::Closed));
        }
    }

    #[test]
    fn child_callbacks_cannot_consume_stop_and_terminal_ack_is_scoped() {
        let mut l = Live::default();
        let mut ack = pending(&mut l, None);
        let mut child = event("PostInvocation", 0);
        child.id = "child".into();
        assert_eq!(l.accept(child, |_| true, |_| {}), json!({}));
        assert_eq!(l.snapshot("one", true).unwrap()["waiting"], true);
        assert_eq!(
            l.accept(event("PostInvocation", 0), |_| true, |_| {}),
            json!({"terminationBehavior":"terminate"})
        );
        assert!(ack.try_recv().is_ok());
        let mut stop = event("Stop", 0);
        stop.reason = Some("TERMINAL_CUSTOM_HOOK".to_owned());
        let mut seen = vec![];
        for _ in 0..2 {
            l.accept(stop.clone(), |_| true, |s| seen.push(s.to_owned()));
        }
        assert_eq!(seen, vec!["one"]);
        assert!(l.snapshot("one", false).unwrap().get("key").is_none());
    }
    #[test]
    fn timeout_or_closed_rpc_denies_injection() {
        for closed in [true, false] {
            let mut live = Live::default();
            let rx = pending(&mut live, Some("never".into()));
            if closed {
                drop(rx)
            } else {
                live.runs
                    .get_mut("one")
                    .unwrap()
                    .pending
                    .as_mut()
                    .unwrap()
                    .until = Instant::now();
            }
            assert_eq!(
                live.accept(event("PreInvocation", 1), |_| true, |_| {}),
                json!({})
            );
        }
    }
    #[test]
    fn events_and_history_are_bounded() {
        let mut live = Live::default();
        for _ in 0..560 {
            let frame = json!({"id":"child","root":"one","event":"PostToolUse","tool":"read_file","arguments":"private"});
            live.accept(Event::parse(frame).unwrap(), |_| true, |_| {});
        }
        assert_eq!(live.recent.len(), 512);
        let records = live.history("one");
        assert_eq!(records.len(), 60);
        assert_eq!(records[0]["title"], "子代理 · 工具返回 · read_file");
        assert!(!json!(records).to_string().contains("private"));
    }
}
