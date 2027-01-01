// The foreground conversation owns one idle subscription, never a second
// writer. A send takes the actual socket (including its event receiver) and
// returns it only after a confirmed terminal snapshot.
use super::*;
use std::sync::Mutex;
use tokio::{
    sync::{oneshot, watch},
    time::Instant,
};

pub(crate) const STALE: &str = "发送前会话状态已变化，消息未发送，请核对后重试";
type Take = oneshot::Sender<oneshot::Sender<Link>>;

struct Visit {
    thread: String,
    events: Channel<Value>,
    idle: Option<Take>,
}
#[derive(Default)]
pub(in crate::connection) struct Focus(Mutex<Option<Visit>>);

pub(super) struct Lease {
    catalog: watch::Receiver<Option<bool>>,
    expires: Instant,
}

impl Lease {
    fn new(mut catalog: watch::Receiver<Option<bool>>) -> Option<Self> {
        if *catalog.borrow_and_update() != Some(true) {
            return None;
        }
        Some(Self {
            catalog,
            expires: Instant::now() + Duration::from_secs(300),
        })
    }
    fn valid(&self) -> bool {
        Instant::now() < self.expires && matches!(self.catalog.has_changed(), Ok(false))
    }
}

pub(in crate::connection) fn benign(msg: &Value) -> bool {
    msg.is_null()
        || (msg.get("id").is_none()
            && (msg["method"] == "thread/tokenUsage/updated"
                || (msg["method"] == "thread/status/changed"
                    && msg["params"]["status"]["type"] == "idle")))
}

impl Link {
    pub(super) fn still_ready(&mut self) -> bool {
        self.lease.as_ref().is_none_or(Lease::valid) && self.ws.quiet()
    }

    // No idle conversation may retain the user's input, a previous response
    // page, or an unbounded stream of events from another writer.
    async fn wait_for_send(
        mut self,
        mut take: oneshot::Receiver<oneshot::Sender<Link>>,
        events: Channel<Value>,
    ) {
        self.page = Value::Null;
        self.refs.clear();
        loop {
            let Some(lease) = &mut self.lease else {
                return;
            };
            tokio::select! {
                biased;
                _ = lease.catalog.changed() => return,
                _ = tokio::time::sleep_until(lease.expires) => return,
                event = self.ws.recv() => {
                    match event {
                        Ok(msg) if benign(&msg) => continue,
                        Err(REVOKED) => {let _=events.send(json!("revoked"));},
                        Ok(_) => {let _=events.send(json!("changed"));},
                        Err(_) => (),
                    }
                    return;
                }
                request = &mut take => {
                    if let Ok(request)=request {let _=request.send(self);}
                    return;
                }
            }
        }
    }
}

impl Client {
    fn focus(&self, thread: Option<String>, events: Channel<Value>, prepare: bool) {
        let mut focus = self.pool.focus.0.lock().unwrap();
        *focus = None;
        let Some(thread) = thread else {
            return;
        };
        if self.device["role"] != "operator" || thread.trim().is_empty() || thread.len() > 128 {
            return;
        }
        let mut visit = Visit {
            thread,
            events,
            idle: None,
        };
        if prepare && self.pending.is_none() {
            self.prepare_idle(&mut visit);
        }
        *focus = Some(visit);
    }

    pub(crate) fn wake_focus(&self, profile: &str, writer: &crate::turn::Writer) {
        let mut focus = self.pool.focus.0.lock().unwrap();
        let Some(visit) = focus.as_mut() else { return };
        // A missing sender means a writer took the subscription or it was
        // explicitly released. Rebuild only an expired/disconnected idle one.
        if self.pending.is_none()
            && visit.idle.as_ref().is_some_and(Take::is_closed)
            && writer.find(profile, Engine::Codex, &visit.thread).is_none()
        {
            self.prepare_idle(visit);
        }
    }

    fn prepare_idle(&self, visit: &mut Visit) {
        let thread = visit.thread.clone();
        let events = visit.events.clone();
        let (send, mut recv) = oneshot::channel();
        visit.idle = Some(send);
        let client = self.clone();
        tokio::spawn(async move {
            // Cancel on navigation, or pass the same resume to an early send.
            let resume = async move {
                if client.pool.catalog().is_none() {
                    client.codex_engine().await?;
                }
                let lease = client.pool.catalog().and_then(Lease::new).ok_or(NO_WRITE)?;
                let (mut link, _) = client.resume_codex(&thread, true, 1).await?;
                link.lease = Some(lease);
                Ok(link)
            };
            tokio::pin!(resume);
            let (result, writer) = tokio::select! {
                biased;
                request = &mut recv => match request {
                    Err(_) => return,
                    Ok(writer) => (resume.await, Some(writer)),
                },
                result = &mut resume => (result, None),
            };
            let link = match result {
                Ok(link) => link,
                Err(REVOKED) => {
                    let _ = events.send(json!("revoked"));
                    return;
                }
                Err(_) => return,
            };
            if let Some(writer) = writer {
                let _ = writer.send(link);
            } else {
                link.wait_for_send(recv, events).await;
            }
        });
    }

    pub(crate) fn release_idle(&self, thread: &str) {
        if let Some(visit) = self
            .pool
            .focus
            .0
            .lock()
            .unwrap()
            .as_mut()
            .filter(|v| v.thread == thread)
        {
            visit.idle = None;
        }
    }

    async fn take_idle(&self, thread: &str) -> Option<Link> {
        let idle = self
            .pool
            .focus
            .0
            .lock()
            .unwrap()
            .as_mut()
            .filter(|v| v.thread == thread)?
            .idle
            .take()?;
        let (send, recv) = oneshot::channel();
        idle.send(send).ok()?;
        let mut link = recv.await.ok()?;
        link.still_ready().then_some(link)
    }

    pub(crate) async fn prepare_send(
        &self,
        op: &Operation,
        files: Vec<media::Media>,
        refs: Vec<resources::Resource>,
        permission: Option<Permission>,
    ) -> Result<Link> {
        if self.device["role"] != "operator" {
            return Err(NO_WRITE);
        }
        if op.selection.is_none() && files.is_empty() && refs.is_empty() && permission.is_none() {
            if let Some(link) = self.take_idle(&op.thread).await {
                return Ok(link);
            }
        } else {
            self.release_idle(&op.thread);
        }
        self.validate_resources(&op.thread, &refs).await?;
        let mut link = self.attach_media(op, true, files).await?;
        link.refs = refs;
        if let Some(choice) = permission {
            link.choose_permission(choice).await?;
        }
        Ok(link)
    }

    pub(crate) fn retain_codex(&self, op: &Operation, mut link: Link, page: &Value) {
        let Some(turn_id) = op.turn_id.as_deref() else {
            return;
        };
        if page["data"][0]["id"] != turn_id || !terminal(&page["data"][0]["status"]) {
            return;
        }
        let mut focus = self.pool.focus.0.lock().unwrap();
        let Some(visit) = focus
            .as_mut()
            .filter(|v| v.thread == op.thread && v.idle.is_none())
        else {
            return;
        };
        if link.lease.is_none() {
            link.lease = self.pool.catalog().and_then(Lease::new);
        }
        if link.lease.is_none() || !link.still_ready() {
            return;
        }
        let (tx, rx) = oneshot::channel();
        visit.idle = Some(tx);
        tokio::spawn(link.wait_for_send(rx, visit.events.clone()));
    }
}

#[tauri::command]
pub(crate) async fn focus_codex(
    state: tauri::State<'_, crate::Session>,
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: String,
    thread: Option<String>,
    events: Channel<Value>,
) -> Result<()> {
    let client = state.lock().await.client(&profile)?;
    let prepare = thread
        .as_deref()
        .is_some_and(|id| writer.find(&profile, Engine::Codex, id).is_none());
    client.focus(thread, events, prepare);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn catalog_recovery_does_not_revive_a_lease() {
        let (tx, rx) = watch::channel(None);
        assert!(Lease::new(rx.clone()).is_none());
        tx.send_replace(Some(true));
        let lease = Lease::new(rx.clone()).unwrap();
        assert!(lease.valid());
        tx.send_replace(Some(false));
        tx.send_replace(Some(true));
        assert!(!lease.valid());
        let next = Lease::new(rx).unwrap();
        drop(tx);
        assert!(!next.valid());
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_focus() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let c = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"operator"},"token":"b".repeat(64)
        }))
        .unwrap();
        let ch = Channel::new(|_| Ok(()));
        let thread = "focus-a";
        c.browse(None, None).await.unwrap();
        c.focus(Some(thread.into()), ch.clone(), true);
        assert!(c.take_idle("focus-b").await.is_none());
        for (text, next) in [("one", 3), ("two", 5)] {
            let mut op = Operation::new(Engine::Codex, thread.into(), text.into()).unwrap();
            let mut link = c.prepare_send(&op, vec![], vec![], None).await.unwrap();
            assert!(link.lease.is_some());
            assert_eq!(c.pool.next_id("/gateway"), 3);
            assert_eq!(c.pool.next_id(ROUTE), next);
            link.start(&mut op).await.unwrap();
            let page = timeout(
                Duration::from_secs(4),
                link.follow(&mut op, &ch, false, &prompts::Inbox::default()),
            )
            .await
            .unwrap()
            .unwrap();
            c.retain_codex(&op, link, &page);
        }
        let mut op = Operation::new(Engine::Codex, thread.into(), "must not send".into()).unwrap();
        let params = json!({"threadId":thread});
        c.call(ROUTE, "test/change", params.clone()).await.unwrap();
        let fallback = c.prepare_send(&op, vec![], vec![], None).await.unwrap();
        assert!(fallback.lease.is_none());
        drop(fallback);
        c.focus(Some(thread.into()), ch.clone(), true);
        let mut link = c.take_idle(thread).await.unwrap();
        c.call("/gateway", "test/offline", params).await.unwrap();
        assert_eq!(link.start(&mut op).await.unwrap_err(), STALE);
        drop(link);
        c.browse(None, None).await.unwrap();
        c.focus(Some(thread.into()), ch.clone(), true);
        let mut link = c.take_idle(thread).await.unwrap();
        c.pool.disconnect(ROUTE).await;
        assert_eq!(link.start(&mut op).await.unwrap_err(), STALE);
        let writer = crate::turn::Writer::default();
        c.focus(Some(thread.into()), ch.clone(), true);
        // A healthy wake must not duplicate the subscription.
        c.wake_focus("test", &writer);
        c.wake_focus("test", &writer);
        let link = c.take_idle(thread).await.unwrap();
        assert_eq!(c.pool.next_id(ROUTE), 3);
        op.turn_id = Some("confirmed".into());
        let page = json!({"data":[{"id":"confirmed","status":"completed"}]});
        c.retain_codex(&op, link, &page);
        c.pool.disconnect("/gateway").await;
        timeout(Duration::from_secs(2), async {
            loop {
                let closed = {
                    let focus = c.pool.focus.0.lock().unwrap();
                    focus.as_ref().unwrap().idle.as_ref().unwrap().is_closed()
                };
                if closed {
                    break;
                }
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        c.wake_focus("test", &writer);
        c.wake_focus("test", &writer);
        let link = c.take_idle(thread).await.unwrap();
        assert_eq!(c.pool.next_id("/gateway"), 3);
        c.retain_codex(&op, link, &page);
        c.release_idle(thread);
        c.wake_focus("test", &writer);
        assert!(c.take_idle(thread).await.is_none());
        c.focus(None, ch, false);
    }
}
