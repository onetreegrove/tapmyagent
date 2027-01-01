use crate::{activity, desktop::Desktop, engines::Engines};
use crate::{codex, private, registry::Registry};
use anyhow::{Context, Result, ensure};
use futures_util::{SinkExt, StreamExt};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::{path::PathBuf, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    net::{TcpListener, TcpStream},
    sync::Semaphore,
    time::{Instant, interval, timeout},
};
use tokio::{
    sync::{broadcast, mpsc, oneshot},
    task::JoinSet,
};
use tokio_rustls::{
    TlsAcceptor,
    rustls::{
        ServerConfig,
        pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject},
    },
};
use tokio_tungstenite::{
    WebSocketStream, accept_hdr_async_with_config,
    tungstenite::{
        Message,
        handshake::server::{Request, Response},
        protocol::{CloseFrame, WebSocketConfig, frame::coding::CloseCode},
    },
};

mod diagnostics;
use diagnostics::{Counters, Outcome, Upstream};

// TLS and the HTTP upgrade share a budget, separate from writes on an
// established session. The handshake semaphore bounds outstanding work.
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(12);
const TIMEOUT: Duration = Duration::from_secs(5);
type Client = WebSocketStream<tokio_rustls::server::TlsStream<TcpStream>>;
struct Session {
    reg: Registry,
    token: String,
    route: String,
    operator: bool,
}
impl Session {
    fn valid(&self) -> bool {
        self.reg
            .authorized(&self.token, &self.route)
            .unwrap_or(false)
    }
}
struct State {
    started: Instant,
    db: PathBuf,
    engines: Engines,
    changes: broadcast::Sender<Value>,
    tls: TlsAcceptor,
}

pub async fn production(
    desktop: Desktop,
    shared: PathBuf,
    tls: PathBuf,
    host: String,
    port: u16,
    engines: Option<Vec<String>>,
) -> Result<()> {
    serve(desktop, shared, tls, host, port, engines, false).await
}
pub async fn isolated(desktop: Desktop, shared: PathBuf, tls: PathBuf) -> Result<()> {
    let mut ids = vec!["agy".into()];
    if !desktop.simulated {
        ids.push("codex".into())
    }
    serve(desktop, shared, tls, "127.0.0.1".into(), 0, Some(ids), true).await
}
async fn serve(
    desktop: Desktop,
    shared: PathBuf,
    tls: PathBuf,
    host: String,
    port: u16,
    ids: Option<Vec<String>>,
    isolated: bool,
) -> Result<()> {
    let db = desktop.state.join("devices.sqlite");
    private(&desktop.state, true)?;
    if db.try_exists()? {
        private(&db, false)?
    }
    let cert = tls.join("tls.pem");
    let key = tls.join("tls.key");
    private(&cert, false)?;
    private(&key, false)?;
    let chain = CertificateDer::pem_file_iter(cert)?.collect::<Result<Vec<_>, _>>()?;
    let cfg = ServerConfig::builder_with_provider(Arc::new(
        tokio_rustls::rustls::crypto::aws_lc_rs::default_provider(),
    ))
    .with_safe_default_protocol_versions()?
    .with_no_client_auth()
    .with_single_cert(chain, PrivateKeyDer::from_pem_file(key)?)?;

    let listener = TcpListener::bind((host.as_str(), port)).await?;
    Registry::open(&db)?;
    let writable = !isolated || desktop.simulated;
    let engines = Engines::new(desktop, shared, ids, writable)?;
    let (changes, _) = broadcast::channel(1024);
    let state = Arc::new(State {
        started: Instant::now(),
        db,
        engines,
        changes,
        tls: TlsAcceptor::from(Arc::new(cfg)),
    });
    if isolated {
        println!("{}", listener.local_addr()?.port())
    }
    let poller = state.engines.agy.clone().map(|agy| {
        let tx = state.changes.clone();
        tokio::spawn(async move {
            let mut tick = interval(Duration::from_millis(800));
            tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! { _ = tick.tick() => {}, _ = agy.changed() => {} }
                if tx.receiver_count() == 0 {
                    continue;
                }
                match agy.poll().await {
                    Ok(items) => {
                        for item in items {
                            let _ = tx.send(item);
                        }
                    }
                    Err(_) => {
                        let _ = tx.send(Value::Null);
                    }
                }
            }
        })
    });
    let slots = Arc::new(Semaphore::new(24));
    let handshakes = Arc::new(Semaphore::new(32));
    let mut parent = BufReader::new(tokio::io::stdin()).lines();
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut counters = Counters::default();
    let mut tasks = JoinSet::new();
    let mut peer = 0;
    loop {
        let (tcp, _) = tokio::select! {
            _ = parent.next_line(),if isolated=> break,
            _ = term.recv()=>break,
            _ = tokio::signal::ctrl_c()=>break,
            Some(done) = tasks.join_next(),if !tasks.is_empty()=>{
                counters.record(done.unwrap_or(Outcome::Task));
                continue
            },
            pair = listener.accept() => pair?,
        };
        let Ok(permit) = handshakes.clone().try_acquire_owned() else {
            counters.record(Outcome::Capacity);
            continue;
        };
        let state = state.clone();
        let slots = slots.clone();
        peer += 1;
        tasks.spawn(async move {
            let mut phase = Outcome::Tls;
            let established = timeout(
                HANDSHAKE_TIMEOUT,
                handshake(tcp, &state, &slots, &mut phase),
            )
            .await;
            drop(permit);
            match established {
                Err(_) if phase == Outcome::Tls => Outcome::TlsTimeout,
                Err(_) => Outcome::UpgradeTimeout,
                Ok(Err(_)) => phase,
                Ok(Ok((ws, session, _slot))) => run(ws, session, &state, peer)
                    .await
                    .unwrap_or_else(|err| Outcome::classify(&err)),
            }
        });
    }
    tasks.shutdown().await;
    if let Some(task) = poller {
        task.abort();
        let _ = task.await;
    }
    if let Some(agy) = &state.engines.agy {
        agy.stop().await
    }
    Ok(())
}

fn authorize(req: &Request, state: &State) -> Result<Session> {
    let route = req.uri().path().to_owned();
    ensure!(
        req.method() == "GET"
            && req.uri().query().is_none()
            && !req.headers().contains_key("origin")
    );
    let token = req
        .headers()
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("Bearer "))
        .ok_or_else(|| anyhow::anyhow!("missing"))?
        .to_owned();
    let reg = Registry::open(&state.db)?;
    ensure!(reg.authorized(&token, &route)?);
    let operator = route != "/pair" && reg.authorized(&token, "/engines/codex")?;
    ensure!(state.engines.allowed(&route, operator));
    Ok(Session {
        reg,
        route,
        token,
        operator,
    })
}
async fn handshake(
    tcp: TcpStream,
    state: &State,
    slots: &Arc<Semaphore>,
    phase: &mut Outcome,
) -> Result<(Client, Session, tokio::sync::OwnedSemaphorePermit)> {
    tcp.set_nodelay(true)?;
    let tls = state.tls.accept(tcp).await?;
    *phase = Outcome::Upgrade;
    let mut accepted = None;
    let config = WebSocketConfig {
        max_message_size: Some(42 << 20),
        max_frame_size: Some(42 << 20),
        ..Default::default()
    };
    let ws = accept_hdr_async_with_config(
        tls,
        |req: &Request, res: Response| {
            let reject = |status| Response::builder().status(status).body(None).unwrap();
            let session = tokio::task::block_in_place(|| authorize(req, state)).map_err(|_| {
                *phase = Outcome::Authorization;
                reject(401)
            })?;
            let slot = slots.clone().try_acquire_owned().map_err(|_| {
                *phase = Outcome::Capacity;
                reject(503)
            })?;
            accepted = Some((session, slot));
            Ok(res)
        },
        Some(config),
    )
    .await?;
    let (session, slot) = accepted.unwrap();
    Ok((ws, session, slot))
}

async fn send(ws: &mut Client, raw: String) -> Result<()> {
    timeout(TIMEOUT, ws.send(Message::Text(raw))).await??;
    Ok(())
}
async fn close(ws: &mut Client, code: CloseCode, reason: &'static str) -> Result<Outcome> {
    timeout(
        TIMEOUT,
        ws.close(Some(CloseFrame {
            code,
            reason: reason.into(),
        })),
    )
    .await??;
    Ok(match reason {
        "revoked" | "expired" => Outcome::Authorization,
        "idle" => Outcome::Timeout,
        "sync unavailable" | "engine unavailable" => Outcome::Upstream,
        _ => Outcome::Protocol,
    })
}
async fn optional<T>(v: &mut Option<T>) -> &mut T {
    match v {
        Some(x) => x,
        None => std::future::pending().await,
    }
}
struct Peer {
    adapter: Option<crate::agy::Agy>,
    id: u64,
    jobs: JoinSet<()>,
}
impl Drop for Peer {
    fn drop(&mut self) {
        if let Some(agy) = &self.adapter {
            agy.forget(self.id)
        }
        self.jobs.abort_all();
    }
}
impl Peer {
    fn request(&mut self, token: String, q: Value, reply: ResponseTarget) -> Result<()> {
        let engine = self
            .adapter
            .clone()
            .ok_or_else(|| anyhow::anyhow!("引擎不可用"))?;
        let id = self.id;
        ensure!(self.jobs.len() < 64, "请求过多");
        self.jobs.spawn(async move {
            let name = q["method"].as_str().unwrap_or("");
            let p = if q["params"].is_null() {
                json!({})
            } else {
                q["params"].clone()
            };
            let result = if matches!(reply, ResponseTarget::Private(_)) && name == "thread/list" {
                engine.activity_roots(&token, p["archived"] == true).await
            } else {
                engine.rpc(id, &token, name, p, !q["id"].is_null()).await
            };
            match reply {
                ResponseTarget::Private(sender) => {
                    let _ = sender.send(result.unwrap_or(Value::Null));
                }
                ResponseTarget::Public(tx, engine_id) => {
                    let msg = match result {
                        Ok(_) if q["id"].is_null() => return,
                        Ok(value) => {
                            let value = if name == "initialize" {
                                json!({"protocol":"agent-v1","engineId":engine_id})
                            } else {
                                value
                            };
                            json!({"id":q["id"],"result":value})
                        }
                        Err(_) if q["id"].is_null() => Value::Null,
                        Err(e) => {
                            let msg = e.to_string();
                            let public = if msg.starts_with("AGY ")
                                || matches!(msg.chars().next(), Some('一'..='龥'))
                            {
                                &msg
                            } else {
                                "请求失败，请检查配对或服务版本"
                            };
                            json!({"id":q["id"],"error":{"code":-32010,"message":public}})
                        }
                    };
                    let _ = tx.send(activity::Event::Reply(msg)).await;
                }
            }
        });
        Ok(())
    }
}
enum ResponseTarget {
    Private(oneshot::Sender<Value>),
    Public(mpsc::Sender<activity::Event>, String),
}
enum Event {
    Tick,
    Change(Result<Value, broadcast::error::RecvError>),
    Activity(activity::Event),
    Codex(Option<tokio_tungstenite::tungstenite::Result<Message>>),
    ClientFrame(Option<tokio_tungstenite::tungstenite::Result<Message>>),
}
async fn run(mut ws: Client, mut s: Session, state: &State, id: u64) -> Result<Outcome> {
    let engines = &state.engines;
    let engine = s.route.strip_prefix("/engines/");
    let is_codex = engine == Some("codex");
    let sample = engine == Some("another-agent");
    let mut up = if is_codex {
        Some(codex::connect(&engines.shared).await.context(Upstream)?)
    } else {
        None
    };
    let mut changes = (engine == Some("agy")).then(|| state.changes.subscribe());
    let adapter = match engine {
        Some("agy") => engines.agy.clone(),
        Some("another-agent") => engines.sample.clone(),
        _ => None,
    };
    let mut peer = Peer {
        id,
        adapter,
        jobs: JoinSet::new(),
    };
    let (out, mut events) = mpsc::channel(32);
    let (requests, inbox) = mpsc::channel(32);
    if engine.is_some() {
        peer.jobs
            .spawn(activity::serve(!sample, is_codex, inbox, out.clone()));
    }
    let prefix = format!("activity-{}-", uuid::Uuid::new_v4());
    let mut pending: HashMap<String, oneshot::Sender<Value>> = HashMap::new();
    let mut sequence = 0u64;
    let mut tick = interval(Duration::from_millis(800));
    let mut last = Instant::now();
    let mut init = false;
    let mut ready = false;
    let mut init_id = Value::Null;
    let mut subscribed = None;
    let mut checked = Instant::now();
    loop {
        let event = tokio::select! {
        _=tick.tick()=>Event::Tick,
        r=async{optional(&mut changes).await.recv().await}=>Event::Change(r),
        Some(e)=events.recv()=>Event::Activity(e),
        _=peer.jobs.join_next(),if !peer.jobs.is_empty()=>continue,
        msg=async{optional(&mut up).await.next().await}=>Event::Codex(msg),
        msg=ws.next()=>Event::ClientFrame(msg)
        };
        if !s.valid() {
            return close(&mut ws, CloseCode::Policy, "revoked").await;
        }
        match event {
            Event::Tick => {
                pending.retain(|_, sender| !sender.is_closed());
                if last.elapsed() > Duration::from_secs(120) {
                    return close(&mut ws, CloseCode::Away, "idle").await;
                }
                if let Some(old) = &mut subscribed
                    && checked.elapsed() >= Duration::from_secs(8)
                {
                    checked = Instant::now();
                    let current = engines.list(s.operator).await;
                    if *old != current && s.valid() {
                        send(
                            &mut ws,
                            json!({"method":"engines/changed","params":current}).to_string(),
                        )
                        .await?;
                        *old = current;
                    }
                }
            }
            Event::Change(Ok(event)) if !event.is_null() => {
                if event["peer"] == id {
                    send(&mut ws,json!({"method":"thread/changed","params":{"threadId":event["threadId"],"state":event["state"]}}).to_string()).await?
                }
            }
            Event::Change(_) => return close(&mut ws, CloseCode::Error, "sync unavailable").await,
            Event::Activity(activity::Event::Reply(reply)) => {
                if reply.is_null() {
                    return close(&mut ws, CloseCode::Policy, "bad request").await;
                }
                send(&mut ws, reply.to_string()).await?;
            }
            Event::Activity(activity::Event::Read(mut q, sender)) => {
                sequence += 1;
                let private_id = format!("{prefix}{sequence}");
                q["id"] = json!(private_id);
                if let Some(up) = &mut up {
                    pending.insert(private_id, sender);
                    timeout(TIMEOUT, up.send(Message::Text(q.to_string())))
                        .await?
                        .context(Upstream)?;
                } else {
                    peer.request(s.token.clone(), q, ResponseTarget::Private(sender))?
                }
            }
            Event::Codex(event) => {
                let raw = match event.transpose().context(Upstream)? {
                    Some(Message::Text(raw)) => raw,
                    Some(Message::Ping(_)) => {
                        up.as_mut().unwrap().flush().await.context(Upstream)?;
                        continue;
                    }
                    Some(Message::Pong(_)) => continue,
                    _ => return close(&mut ws, CloseCode::Error, "engine unavailable").await,
                };
                ensure!(!raw.contains(['\r', '\n']));
                if !init_id.is_null() || raw.contains(&prefix) {
                    let q: Value = serde_json::from_str(&raw)?;
                    if q["method"].is_null() {
                        if let Some(key) = q["id"].as_str()
                            && key.starts_with(&prefix)
                        {
                            if let Some(sender) = pending.remove(key) {
                                let _ = sender.send(q["result"].clone());
                            }
                            continue;
                        }
                        if !init_id.is_null() && q["id"] == init_id && !q["result"].is_null() {
                            send(&mut ws,json!({"id":init_id.take(),"result":{"protocol":"agent-v1","engineId":"codex"}}).to_string()).await?;
                            continue;
                        }
                    }
                }
                send(&mut ws, raw).await?;
            }
            Event::ClientFrame(event) => {
                last = Instant::now();
                let raw = match event.transpose()? {
                    Some(Message::Text(raw)) => raw,
                    Some(Message::Ping(_)) => {
                        ws.flush().await?;
                        continue;
                    }
                    Some(Message::Pong(_)) => continue,
                    Some(Message::Binary(_)) => {
                        return close(&mut ws, CloseCode::Policy, "expired").await;
                    }
                    _ => return Ok(Outcome::Closed),
                };
                if !is_codex && raw.encode_utf16().count() > 65536 {
                    return close(&mut ws, CloseCode::Policy, "bad request").await;
                }
                let q: Value = serde_json::from_str(&raw).unwrap_or_default();
                let method = q["method"].as_str().unwrap_or("");
                let request_id = &q["id"];
                if engine.is_some()
                    && init
                    && (matches!(method, "activity/list" | "activity/search")
                        || (is_codex && method == "activity/file"))
                    && !request_id.is_null()
                {
                    ensure!(!is_codex || ready);
                    ensure!(requests.try_send(q).is_ok(), "请求过多");
                    continue;
                }
                if let Some(up) = &mut up {
                    ensure!(q.is_object() && !raw.contains(['\r', '\n']));
                    if !init {
                        ensure!(method == "initialize" && !request_id.is_null());
                        init_id = request_id.clone();
                        init = true
                    }
                    if method == "initialized" {
                        ready = true
                    }
                    timeout(TIMEOUT, up.send(Message::Text(raw)))
                        .await?
                        .context(Upstream)?;
                    continue;
                }
                let result = match (s.route.as_str(), method) {
                    _ if (!init && method != "initialize") || method.is_empty() => None,
                    ("/pair" | "/gateway", "initialize") => {
                        init = true;
                        Some(json!({"protocol":"gateway-v1","channel":&s.route[1..]}))
                    }
                    ("/pair" | "/gateway", "initialized") => continue,
                    ("/pair", "device/pair") if !request_id.is_null() => s.reg.claim(&s.token).ok(),
                    ("/gateway", "engines/list") if !request_id.is_null() => {
                        let list = engines.list(s.operator).await;
                        if !s.valid() {
                            return close(&mut ws, CloseCode::Policy, "revoked").await;
                        }
                        if q["params"]["subscribe"] == true {
                            subscribed = Some(list.clone());
                            checked = Instant::now()
                        }
                        let mut result = list;
                        if q["params"]["diagnostics"] == true {
                            result["gateway"] = json!({"version":env!("CARGO_PKG_VERSION"),"uptime":state.started.elapsed().as_secs()});
                        }
                        Some(result)
                    }
                    _ if engine.is_some() => {
                        if sample && method == "thread/resume" {
                            engines.sample_online.store(false, Ordering::Relaxed)
                        }
                        init = true;
                        peer.request(
                            s.token.clone(),
                            q,
                            ResponseTarget::Public(out.clone(), engine.unwrap().into()),
                        )?;
                        continue;
                    }
                    _ => None,
                };
                if let Some(result) = result {
                    if !request_id.is_null() {
                        send(
                            &mut ws,
                            json!({"id":request_id,"result":result}).to_string(),
                        )
                        .await?
                    }
                } else if request_id.is_null() {
                    return close(&mut ws, CloseCode::Policy, "bad request").await;
                } else {
                    send(&mut ws,json!({"id":request_id,"error":{"code":-32010,"message":"请求失败，请检查配对或服务版本"}}).to_string()).await?
                }
            }
        }
    }
}
