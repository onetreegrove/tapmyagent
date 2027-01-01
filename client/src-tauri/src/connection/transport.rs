// A Client and its clones share one authenticated wire per route. The driver
// owns all I/O. A Socket pins one generation, so a turn can never silently
// continue on a different peer after an ambiguous failure.
use super::*;
use std::{collections::HashMap, sync::Mutex};
use tokio::{
    sync::{mpsc, oneshot, watch, Notify, OnceCell},
    time::Instant,
};

type Slot = Arc<OnceCell<Result<Arc<Live>>>>;
#[derive(Default)]
pub(super) struct Pool {
    slots: Mutex<HashMap<String, Slot>>,
    pub(super) focus: codex::Focus,
}

struct Live {
    tx: mpsc::Sender<Command>,
    catalog: watch::Receiver<Option<bool>>,
    stopped: watch::Receiver<Option<&'static str>>,
    probe: Arc<Notify>,
    cleanup: Arc<Notify>,
    #[cfg(test)]
    next: Arc<std::sync::atomic::AtomicU64>,
}

impl Live {
    fn error(&self) -> &'static str {
        self.stopped.borrow().unwrap_or(INTERRUPTED)
    }
    fn start(wire: Wire) -> Arc<Self> {
        let (tx, rx) = mpsc::channel(64);
        let (done, stopped) = watch::channel(None);
        let probe = Arc::new(Notify::new());
        let cleanup = Arc::new(Notify::new());
        let mut driver = Driver::new(wire);
        let live = Arc::new(Self {
            tx,
            catalog: driver.catalog.subscribe(),
            stopped,
            probe: probe.clone(),
            cleanup: cleanup.clone(),
            #[cfg(test)]
            next: driver.next.clone(),
        });
        // Never retain the pool or command sender in this task. Dropping the
        // last client and pinned handle shuts down the connection.
        tokio::spawn(async move {
            let error = driver
                .run(rx, probe, cleanup)
                .await
                .err()
                .unwrap_or(INTERRUPTED);
            let _ = done.send(Some(error));
            driver.catalog.send_replace(None);
            driver.pending.clear();
            driver.listeners.clear();
            let _ = timeout(Duration::from_millis(250), driver.wire.close(None)).await;
        });
        live
    }
}

impl Pool {
    pub(super) fn catalog(&self) -> Option<watch::Receiver<Option<bool>>> {
        let slots = self.slots.lock().unwrap();
        let live = slots.get("/gateway")?.get()?.as_ref().ok()?;
        if live.stopped.borrow().is_some() {
            return None;
        }
        Some(live.catalog.clone())
    }
}

impl Client {
    pub(crate) fn probe(&self) {
        for slot in self.pool.slots.lock().unwrap().values() {
            if let Some(Ok(live)) = slot.get() {
                live.probe.notify_one();
            }
        }
    }
    pub(super) async fn open(&self, route: &str) -> Result<Socket> {
        let slot = {
            let mut slots = self.pool.slots.lock().unwrap();
            // A revoked device affects the whole pairing. An engine-specific
            // 401 (DENIED) remains retryable on the next explicit request.
            if slots.values().any(|slot| match slot.get() {
                Some(Ok(live)) => *live.stopped.borrow() == Some(REVOKED),
                Some(Err(REVOKED)) => true,
                _ => false,
            }) {
                return Err(REVOKED);
            }
            let slot = slots.entry(route.to_owned()).or_default();
            let replace = match slot.get() {
                Some(Ok(live)) => match *live.stopped.borrow() {
                    Some(REVOKED) => return Err(REVOKED),
                    Some(_) => true,
                    None => false,
                },
                Some(Err(REVOKED)) => return Err(REVOKED),
                Some(Err(_)) => true,
                None => false,
            };
            if replace {
                *slot = Slot::default();
            }
            slot.clone()
        };
        let live = slot
            .get_or_init(|| async {
                timeout(
                    Duration::from_secs(20),
                    self.dial(route, route == "/engines/codex"),
                )
                .await
                .map_err(|_| HANDSHAKE_TIMEOUT)?
                .map(Live::start)
            })
            .await
            .clone()?;
        Ok(Socket { live, events: None })
    }
}

type Events = mpsc::Sender<Value>;
type Reply = oneshot::Sender<Result<Value>>;
enum Command {
    Request {
        method: String,
        params: Value,
        reply: Reply,
        events: Option<Events>,
    },
    Respond(Value, oneshot::Sender<Result<()>>),
    #[cfg(test)]
    Stop,
}

pub(super) struct Socket {
    live: Arc<Live>,
    events: Option<mpsc::Receiver<Value>>,
}
impl Drop for Socket {
    fn drop(&mut self) {
        if self.events.take().is_some() {
            self.live.cleanup.notify_one();
        }
    }
}

impl Socket {
    pub(super) fn isolated(wire: Wire) -> Self {
        Self {
            live: Live::start(wire),
            events: None,
        }
    }

    pub(super) fn quiet(&mut self) -> bool {
        let Some(events) = &mut self.events else {
            return false;
        };
        if self.live.stopped.borrow().is_some() {
            return false;
        }
        loop {
            match events.try_recv() {
                Ok(msg) if codex::benign(&msg) => continue,
                Err(mpsc::error::TryRecvError::Empty) => return true,
                _ => return false,
            }
        }
    }

    async fn enqueue(&self, cmd: Command) -> Result<()> {
        self.live.tx.send(cmd).await.map_err(|_| self.live.error())
    }
    pub(super) async fn request(&mut self, method: &str, params: Value) -> Result<Value> {
        let (reply, rx) = oneshot::channel();
        let events = if self.events.is_none()
            && matches!(method, "thread/resume" | "thread/start" | "thread/fork")
        {
            let (tx, rx) = mpsc::channel(512);
            self.events = Some(rx);
            Some(tx)
        } else {
            None
        };
        self.enqueue(Command::Request {
            method: method.into(),
            params,
            reply,
            events,
        })
        .await?;
        rx.await.map_err(|_| self.live.error())?
    }
    pub(super) async fn respond(&self, msg: Value) -> Result<()> {
        let (tx, rx) = oneshot::channel();
        self.enqueue(Command::Respond(msg, tx)).await?;
        rx.await.map_err(|_| self.live.error())?
    }
    pub(super) async fn recv(&mut self) -> Result<Value> {
        self.events
            .as_mut()
            .ok_or(INTERRUPTED)?
            .recv()
            .await
            .ok_or_else(|| self.live.error())
    }
}

struct Listener {
    events: Events,
    control: Option<String>,
}
struct Pending {
    catalog: Option<bool>,
    reply: Reply,
    created: Option<Events>,
}
struct Driver {
    wire: Wire,
    catalog: watch::Sender<Option<bool>>,
    id: u64,
    pending: HashMap<u64, Pending>,
    listeners: HashMap<String, Vec<Listener>>,
    #[cfg(test)]
    next: Arc<std::sync::atomic::AtomicU64>,
}

impl Driver {
    fn new(wire: Wire) -> Self {
        Self {
            wire,
            catalog: watch::channel(None).0,
            id: 2,
            pending: HashMap::new(),
            listeners: HashMap::new(),
            #[cfg(test)]
            next: Arc::new(std::sync::atomic::AtomicU64::new(2)),
        }
    }
    async fn send(&mut self, msg: Message) -> Result<()> {
        // Large local media can take the full turn/start budget to upload.
        let seconds = if msg.len() > 65536 { 20 } else { 5 };
        timeout(Duration::from_secs(seconds), self.wire.send(msg))
            .await
            .map_err(|_| INTERRUPTED)?
            .map_err(|_| INTERRUPTED)
    }
    async fn issue(&mut self, method: &str, params: Value) -> Result<u64> {
        let id = self.id;
        self.id += 1;
        #[cfg(test)]
        self.next
            .store(self.id, std::sync::atomic::Ordering::Relaxed);
        let mut request = json!({"id":id,"method":method});
        request["params"] = params;
        self.send(Message::Text(request.to_string())).await?;
        Ok(id)
    }
    fn listen(&mut self, thread: &str, events: Events) {
        self.listeners
            .entry(thread.into())
            .or_default()
            .push(Listener {
                events,
                control: None,
            });
    }
    async fn prune(&mut self) -> Result<()> {
        let mut empty = vec![];
        self.listeners.retain(|thread, list| {
            list.retain(|l| !l.events.is_closed());
            if list.is_empty() {
                empty.push(thread.clone());
            }
            !list.is_empty()
        });
        for thread in empty {
            self.issue("thread/unsubscribe", json!({"threadId":thread}))
                .await?;
        }
        Ok(())
    }
    async fn command(&mut self, cmd: Command) -> Result<()> {
        match cmd {
            Command::Request {
                method,
                params,
                reply,
                mut events,
            } => {
                if reply.is_closed() {
                    return Ok(());
                }
                self.pending
                    .retain(|_, p| !p.reply.is_closed() || p.created.is_some());
                if self.pending.len() >= 64 {
                    let _ = reply.send(Err(OVERLOADED));
                    return Ok(());
                }
                // An approval can precede even the resume acknowledgement.
                if method == "thread/resume" {
                    if let (Some(thread), Some(tx)) = (params["threadId"].as_str(), events.take()) {
                        self.listen(thread, tx);
                    }
                }
                let catalog = (method == "engines/list").then(|| params["subscribe"] == true);
                let id = self.issue(&method, params).await?;
                self.pending.insert(
                    id,
                    Pending {
                        catalog,
                        reply,
                        created: events,
                    },
                );
            }
            Command::Respond(msg, ack) => {
                if ack.is_closed() {
                    return Ok(());
                }
                if msg.get("method").is_some() {
                    let thread = msg["params"]["threadId"].as_str().ok_or(INTERRUPTED)?;
                    if let Some(list) = self.listeners.get_mut(thread) {
                        for l in list {
                            l.control = msg["id"].as_str().map(str::to_owned);
                        }
                    }
                }
                self.send(Message::Text(msg.to_string())).await?;
                let _ = ack.send(Ok(()));
            }
            #[cfg(test)]
            Command::Stop => return Err(INTERRUPTED),
        }
        Ok(())
    }
    fn update_catalog(&self, result: &Value, subscribe: bool) {
        let allowed = codex::engine_entry(result).is_some();
        self.catalog.send_if_modified(|old| {
            if (!subscribe && old.is_none()) || *old == Some(allowed) {
                return false;
            }
            *old = Some(allowed);
            true
        });
    }

    async fn dispatch(&mut self, mut msg: Value) -> Result<()> {
        if msg["method"] == "engines/changed" {
            self.update_catalog(&msg["params"], false);
            return Ok(());
        }
        // Server requests have their own id namespace; never consume a
        // pending client RPC just because the two numbers coincide.
        if msg.get("method").is_none() {
            if let Some(id) = msg["id"].as_u64() {
                if let Some(Pending {
                    reply,
                    created,
                    catalog,
                }) = self.pending.remove(&id)
                {
                    let result = decode_reply(&mut msg);
                    if let Some(subscribe) = catalog {
                        self.update_catalog(result.as_ref().unwrap_or(&Value::Null), subscribe);
                    }
                    if let (Some(events), Ok(v)) = (created, &result) {
                        if let Some(thread) = v["thread"]["id"].as_str() {
                            self.listen(thread, events);
                            self.prune().await?;
                        }
                    }
                    let _ = reply.send(result);
                }
                return Ok(());
            }
        }
        let thread = msg["params"]["threadId"].as_str();
        let mut overflow = false;
        for (key, list) in &mut self.listeners {
            list.retain_mut(|l| {
                if !msg.is_null() && thread != Some(key.as_str()) {
                    if msg.get("method").is_some()
                        || l.control.is_none()
                        || l.control.as_deref() != msg["id"].as_str()
                    {
                        return true;
                    }
                    l.control = None;
                }
                // Never block unrelated chats or silently skip an approval.
                // A lagging tracker must reattach and reconcile its snapshot.
                let ok = l.events.try_send(msg.clone()).is_ok();
                overflow |= !ok;
                ok
            });
        }
        if overflow {
            self.prune().await?;
        }
        Ok(())
    }
    async fn run(
        &mut self,
        mut rx: mpsc::Receiver<Command>,
        probe: Arc<Notify>,
        cleanup: Arc<Notify>,
    ) -> Result<()> {
        let heartbeat = Duration::from_secs(20);
        let mut deadline = Instant::now() + heartbeat;
        let mut probing = false;
        let mut next_probe = Instant::now();
        let mut slow = None;
        loop {
            tokio::select! {
                cmd = rx.recv() => {
                    let Some(cmd) = cmd else { return Ok(()) };
                    self.command(cmd).await?;
                    // Probe a slow RPC well before its 20s deadline. Healthy
                    // sockets can continue to wait for the server's reply.
                    if !probing && !self.pending.is_empty() && slow.is_none() {
                        slow = Some(Instant::now() + Duration::from_secs(4));
                    }
                }
                msg = next_wire(&mut self.wire) => {
                    let msg = msg?;
                    if msg.is_null() {
                        probing = false;
                        deadline = Instant::now() + heartbeat;
                    }
                    self.dispatch(msg).await?;
                    if self.pending.is_empty() { slow = None; }
                }
                _ = cleanup.notified() => self.prune().await?,
                // Android, WebView and the foreground transition can all
                // signal the same handover. Consume duplicates even in flight.
                _ = probe.notified() => {
                    if !probing && Instant::now() >= next_probe {
                        deadline = Instant::now();
                    }
                }
                _ = tokio::time::sleep_until(deadline.min(slow.unwrap_or(deadline))) => {
                    if probing { return Err(INTERRUPTED); }
                    self.send(Message::Ping(vec![])).await?;
                    slow = None;
                    probing = true;
                    next_probe = Instant::now() + Duration::from_secs(1);
                    deadline = Instant::now() + Duration::from_secs(6);
                }
            }
        }
    }
}

#[cfg(test)]
impl Pool {
    fn live(&self, route: &str) -> Arc<Live> {
        self.slots.lock().unwrap()[route]
            .get()
            .unwrap()
            .clone()
            .unwrap()
    }
    pub(super) fn next_id(&self, route: &str) -> u64 {
        self.live(route)
            .next
            .load(std::sync::atomic::Ordering::Relaxed)
    }
    pub(super) async fn disconnect(&self, route: &str) {
        let live = self.live(route);
        let mut stopped = live.stopped.clone();
        live.tx.send(Command::Stop).await.unwrap();
        stopped.changed().await.unwrap();
    }
}
