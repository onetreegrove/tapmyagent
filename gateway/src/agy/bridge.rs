use super::*;
use std::{
    fs,
    io::Write,
    os::unix::fs::{FileTypeExt, MetadataExt, OpenOptionsExt, PermissionsExt},
    path::Path,
    process::Stdio,
};
use tokio::{
    io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{UnixListener, UnixStream},
    process::Command,
    sync::{Semaphore, mpsc, oneshot},
    time::timeout,
};

struct Request {
    body: Value,
    done: oneshot::Sender<String>,
}
struct Link {
    tx: mpsc::Sender<Request>,
    models: bool,
}
#[derive(Default)]
pub(super) struct Bridge(Mutex<Option<Link>>);
fn enabled(dir: &Path) -> bool {
    dir.join("agy-enabled").exists()
}
fn socket(path: &Path) -> Result<()> {
    let m = path.symlink_metadata()?;
    ensure!(
        m.file_type().is_socket() && m.mode() & 0o077 == 0 && m.uid() == unsafe { libc::getuid() },
        "AGY 本地通道权限异常"
    );
    Ok(())
}
fn listener(path: &Path) -> Result<UnixListener> {
    if path.symlink_metadata().is_ok() {
        socket(path)?;
        ensure!(
            std::os::unix::net::UnixStream::connect(path)
                .is_err_and(|e| e.kind() == std::io::ErrorKind::ConnectionRefused),
            "AGY 本地通道已被占用"
        );
        fs::remove_file(path)?;
    }
    let sock = UnixListener::bind(path)?;
    fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
    Ok(sock)
}
fn connected(dir: &Path, models: bool) -> Result<()> {
    let path = dir.join("agy-connected");
    let mut f = fs::OpenOptions::new()
        .create(true)
        .truncate(true)
        .write(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)?;
    if models {
        f.write_all(b"models")?
    }
    Ok(())
}
impl Bridge {
    pub(super) fn models(&self) -> bool {
        self.0.lock().unwrap().as_ref().is_some_and(|l| l.models)
    }
    pub(super) fn online(&self, dir: &Path) -> bool {
        enabled(dir)
            && self
                .0
                .lock()
                .unwrap()
                .as_ref()
                .is_some_and(|l| !l.tx.is_closed())
    }
    pub(super) fn submit(&self, dir: &Path, body: Value) -> Option<oneshot::Receiver<String>> {
        let link = self.0.lock().unwrap();
        let l = link.as_ref()?;
        if !enabled(dir) || (!l.models && body.get("model").is_some()) {
            return None;
        }
        let (done, rx) = oneshot::channel();
        l.tx.try_send(Request { body, done }).ok()?;
        Some(rx)
    }
    fn disconnect(&self, dir: &Path) {
        *self.0.lock().unwrap() = None;
        let _ = fs::remove_file(dir.join("agy-connected"));
    }
    pub(super) fn cleanup(&self, dir: &Path) {
        self.disconnect(dir);
        for name in ["agy.sock", "agy-hook.sock"] {
            let path = dir.join(name);
            if socket(&path).is_ok() {
                let _ = fs::remove_file(path);
            }
        }
    }
}
impl Agy {
    pub(super) fn start_listeners(&self) -> Result<()> {
        let dir = &self.0.desktop.state;
        crate::private(dir, true)?;
        let side = listener(&dir.join("agy.sock"))?;
        let hooks = listener(&dir.join("agy-hook.sock"))?;
        delivery::init(&self.0.db.lock().unwrap())?;
        self.0.bridge.disconnect(dir);
        let mut tasks = self.0.tasks.lock().unwrap();
        let this = self.clone();
        tasks.push(tokio::spawn(async move {
            let mut children = tokio::task::JoinSet::new();
            while let Ok((sock, _)) = side.accept().await {
                while children.try_join_next().is_some() {}
                let dir = &this.0.desktop.state;
                if !enabled(dir) {
                    continue;
                }
                let (tx, rx) = mpsc::channel(64);
                {
                    let mut link = this.0.bridge.0.lock().unwrap();
                    if link.is_some() || connected(dir, false).is_err() {
                        continue;
                    }
                    *link = Some(Link { tx, models: false });
                }
                let client = this.clone();
                children.spawn(async move {
                    let _ = client.exchange(sock, rx).await;
                    client.0.bridge.disconnect(&client.0.desktop.state);
                    client.0.live.lock().unwrap().clear();
                });
            }
        }));
        let this = self.clone();
        tasks.push(tokio::spawn(async move {
            let slots = Arc::new(Semaphore::new(32));
            let mut children = tokio::task::JoinSet::new();
            while let Ok((sock, _)) = hooks.accept().await {
                while children.try_join_next().is_some() {}
                let Ok(permit) = slots.clone().try_acquire_owned() else {
                    continue;
                };
                let client = this.clone();
                children.spawn(async move {
                    let _permit = permit;
                    let _ = timeout(Duration::from_millis(1500), client.hook(sock)).await;
                });
            }
        }));
        Ok(())
    }
    async fn hook(&self, mut sock: UnixStream) -> Result<()> {
        let mut line = String::new();
        BufReader::new((&mut sock).take(2049))
            .read_line(&mut line)
            .await?;
        ensure!(line.len() <= 2048 && line.ends_with('\n'));
        let this = self.clone();
        let v = spawn_blocking(move || {
            if this.enabled()
                && let Ok(input) = serde_json::from_str(&line)
            {
                let result = this.accept(input);
                this.invalidate();
                result
            } else {
                json!({})
            }
        })
        .await?;
        sock.write_all(format!("{v}\n").as_bytes()).await?;
        Ok(())
    }
    async fn exchange(&self, socket: UnixStream, mut rx: mpsc::Receiver<Request>) -> Result<()> {
        let (incoming, mut outgoing) = socket.into_split();
        let mut reader = BufReader::new(incoming);
        let mut buf = Vec::new();
        let mut pending: HashMap<String, oneshot::Sender<String>> = HashMap::new();
        loop {
            tokio::select! {
             frame=read_json(&mut reader,&mut buf)=>{
              let frame=frame?;
              let status=frame["status"].as_str().context("AGY 状态无效")?;
              if status=="models"{
               connected(&self.0.desktop.state,true)?;
               if let Some(link)=self.0.bridge.0.lock().unwrap().as_mut(){link.models=true;}
               continue;
              }
              ensure!(matches!(status,"submitted"|"conflict"|"unknown"));
              if let Some(done)=pending.remove(frame["id"].as_str().unwrap_or_default()){let _=done.send(status.to_owned());}
             }
             item=rx.recv()=>{
              let Some(Request{body,done})=item else{return Ok(())};
              pending.retain(|_,d|!d.is_closed());
              if done.is_closed(){continue}
              if !self.online(){let _=done.send("conflict".into());continue}
              let id=Uuid::new_v4().to_string();
              let line=format!("{}\n",json!({"id":id,"request":body}));
              pending.insert(id,done);
              timeout(Duration::from_secs(2),outgoing.write_all(line.as_bytes())).await??;
             }
            }
        }
    }
}
// Keep already consumed bytes across select! cancellations, with a hard bound.
async fn read_json(reader: &mut (impl AsyncBufRead + Unpin), buf: &mut Vec<u8>) -> Result<Value> {
    loop {
        let part = reader.fill_buf().await?;
        ensure!(!part.is_empty());
        let n = part
            .iter()
            .position(|b| *b == b'\n')
            .map_or(part.len(), |n| n + 1);
        ensure!(buf.len() + n <= 65536);
        buf.extend_from_slice(&part[..n]);
        reader.consume(n);
        if buf.last() == Some(&b'\n') {
            let v = serde_json::from_slice(buf)?;
            buf.clear();
            return Ok(v);
        }
    }
}
async fn agent_send(desktop: &Desktop, request: &Value) -> Result<&'static str> {
    let id = request["threadId"].as_str().context("无效的会话")?;
    let text = request["text"].as_str().context("无效的消息")?;
    ensure!(valid_id(id) && valid_message(text) && request["revision"].is_string());
    let mut cmd = Command::new(desktop.base.join("antigravity/bin/agentapi"));
    cmd.args(["send-message", "--as-user"]);
    if let Some(model) = request.get("model") {
        let model = model
            .as_str()
            .filter(|v| valid_model(v))
            .context("模型格式无效")?;
        cmd.arg(format!("--model={model}"));
    }
    if !enabled(&desktop.state)
        || !desktop
            .head(id)
            .is_ok_and(|h| h["revision"] == request["revision"])
    {
        return Ok("conflict");
    }
    let mut child = cmd
        .args([id, text])
        .kill_on_drop(true)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let mut data = Vec::new();
    let n = child
        .stdout
        .take()
        .context("无响应")?
        .take(65537)
        .read_to_end(&mut data)
        .await?;
    ensure!(n <= 65536 && child.wait().await?.success());
    let v: Value = serde_json::from_slice(&data)?;
    ensure!(
        (v["error"].is_null() || v["error"] == false)
            && !v["response"].is_null()
            && v["response"] != false
    );
    Ok("submitted")
}
async fn connect(desktop: &Desktop) -> Result<()> {
    crate::private(&desktop.state, true)?;
    let path = desktop.state.join("agy.sock");
    socket(&path)?;
    let (incoming, mut outgoing) = UnixStream::connect(path).await?.into_split();
    outgoing.write_all(b"{\"status\":\"models\"}\n").await?;
    let mut reader = BufReader::new(incoming);
    let mut buf = Vec::new();
    let mut tasks = tokio::task::JoinSet::new();
    loop {
        tokio::select! {
         frame=read_json(&mut reader,&mut buf)=>{
          let frame=frame?;
          ensure!(tasks.len()<64);
          let source=desktop.clone();
          tasks.spawn(async move{
           let status=timeout(Duration::from_secs(25),agent_send(&source,&frame["request"])).await.ok().and_then(Result::ok).unwrap_or("unknown");
           format!("{}\n",json!({"id":frame["id"],"status":status}))
          });
         }
         Some(line)=tasks.join_next(),if !tasks.is_empty()=>outgoing.write_all(line?.as_bytes()).await?,
        }
    }
}
pub async fn sidecar(desktop: Desktop) -> Result<()> {
    ensure!(
        std::env::var_os("ANTIGRAVITY_EXECUTABLE_DATA_DIR").is_some_and(|v| !v.is_empty()),
        "仅允许 AGY 桌面启动扩展"
    );
    loop {
        if enabled(&desktop.state) && desktop.running() {
            let _ = connect(&desktop).await;
        }
        tokio::time::sleep(Duration::from_millis(2500)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::registry::Registry;
    use std::path::PathBuf;

    struct Temp(PathBuf);
    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    // No real AGY process, live device DB, or desktop credentials. The child
    // records the exact arguments of all calls, exposing replays.
    #[tokio::test]
    async fn native_sidecar_round_trip() -> Result<()> {
        let tmp = Temp(PathBuf::from("/tmp").join(format!("tma-agy-{}", Uuid::new_v4())));
        let dir = &tmp.0;
        fs::create_dir(dir)?;
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
        let desktop = Desktop {
            state: dir.clone(),
            base: dir.clone(),
            plist: dir.join("none"),
            version: "test".into(),
            simulated: true,
        };
        for sub in [
            "antigravity/bin",
            "antigravity/conversations",
            "config/projects",
        ] {
            fs::create_dir_all(dir.join(sub))?;
        }
        fs::write(dir.join("config/projects/p.json"),json!({"id":"p","name":"P","projectResources":{"resources":[{"folderUri":"file:///tmp"}]}}).to_string())?;
        let summary = Connection::open(dir.join("antigravity/conversation_summaries.db"))?;
        summary.execute_batch("CREATE TABLE conversation_summaries(conversation_id,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);
            CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets,archived,chunk_first_step,chunk_last_step);
            INSERT INTO conversation_summaries VALUES('one','p','One','2026-12-26',0,'CASCADE_RUN_STATUS_IDLE',2,'','antigravity',0);
            INSERT INTO conversations_fts VALUES('one',0,'question','answer','[[0,0]]','[[1,0]]',0,0,1);")?;
        Connection::open(dir.join("antigravity/conversations/one.db"))?.execute_batch(
            "CREATE TABLE steps(idx,step_type,status); INSERT INTO steps VALUES(0,14,3),(1,15,3)",
        )?;
        let api = dir.join("antigravity/bin/agentapi");
        fs::write(
            &api,
            r#"#!/bin/sh
set -eu
printf '%s\n' "$@" >> "$0.calls"
printf '{"response":{}}\n'
"#,
        )?;
        fs::set_permissions(&api, fs::Permissions::from_mode(0o700))?;
        let path = dir.join("devices.sqlite");
        let mut reg = Registry::open(&path)?;
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
        let viewer = reg.issue("viewer")?;
        let viewer = reg.claim(&viewer)?;
        let grant = reg.issue("operator")?;
        let op = reg.claim(&grant)?;
        let token = op["token"].as_str().unwrap();
        fs::write(dir.join("agy-enabled"), "")?;
        let a = Agy::new(desktop.clone(), true)?;
        let side = desktop.clone();
        let worker = tokio::spawn(async move { connect(&side).await });
        timeout(Duration::from_secs(3), async {
            while !a.0.bridge.models() {
                tokio::time::sleep(Duration::from_millis(10)).await
            }
        })
        .await?;
        a.rpc(1, token, "initialize", json!({}), true).await?;
        a.0.models
            .read(|| Ok(b"flash\tFlash\npro\tPro\n".to_vec()))?;
        let first = a
            .rpc(1, token, "model/list", json!({"limit":1}), true)
            .await?;
        assert_eq!(first["data"][0]["model"], "flash");
        let next = a
            .rpc(
                1,
                token,
                "model/list",
                json!({"cursor":first["nextCursor"]}),
                true,
            )
            .await?;
        assert_eq!(next["data"][0]["model"], "pro");
        let hidden = a
            .rpc(
                2,
                viewer["token"].as_str().unwrap(),
                "model/list",
                json!({}),
                true,
            )
            .await?;
        assert_eq!(hidden["data"], json!([]));
        assert!(
            a.rpc(1, token, "model/list", json!({}), false)
                .await
                .is_err()
        );
        let snap = a
            .rpc(1, token, "thread/resume", json!({"threadId":"one"}), true)
            .await?;
        let request = json!({"threadId":"one","clientId":Uuid::new_v4().to_string(),"revision":snap["inputRevision"],"text":"测试文本","model":"pro"});
        for method in [
            "message/submit",
            "message/receipt",
            "desktop/control",
            "desktop/inspect",
            "desktop/quota",
            "fs/getMetadata",
            "fs/readFile",
            "input/paths",
            "input/slashSkills",
        ] {
            assert!(
                a.rpc(
                    2,
                    viewer["token"].as_str().unwrap(),
                    method,
                    request.clone(),
                    true
                )
                .await
                .is_err()
            );
        }
        for method in [
            "message/submit",
            "message/receipt",
            "desktop/inspect",
            "desktop/control",
            "fs/getMetadata",
        ] {
            assert!(
                a.rpc(1, token, method, request.clone(), false)
                    .await
                    .is_err()
            );
        }
        for change in [
            "source='CLI'",
            "not_fully_idle=1",
            "nesting_depth=1",
            "project_id='other'",
            "last_modified_time='2027-01-01'",
        ] {
            summary.execute_batch(&format!("UPDATE conversation_summaries SET {change}"))?;
            assert_eq!(
                a.rpc(1, token, "message/submit", request.clone(), true)
                    .await?["status"],
                "conflict"
            );
            summary.execute_batch("UPDATE conversation_summaries SET source='',not_fully_idle=0,nesting_depth=0,project_id='p',last_modified_time='2026-12-26'")?;
        }
        summary.execute_batch("UPDATE conversations_fts SET archived=1")?;
        assert_eq!(
            a.rpc(1, token, "message/submit", request.clone(), true)
                .await?["status"],
            "conflict"
        );
        summary.execute_batch("UPDATE conversations_fts SET archived=0")?;
        assert!(!api.with_extension("calls").exists());
        assert_eq!(
            a.rpc(1, token, "message/submit", request.clone(), true)
                .await?["status"],
            "sending"
        );
        timeout(Duration::from_secs(5), async {
            loop {
                let status = a
                    .rpc(1, token, "message/receipt", request.clone(), true)
                    .await
                    .unwrap();
                if status["status"] != "sending" {
                    assert_eq!(status["status"], "submitted");
                    break;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await?;
        assert_eq!(
            a.rpc(1, token, "message/submit", request.clone(), true)
                .await?["status"],
            "submitted"
        );
        for changed in [Some("flash"), None] {
            let mut retry = request.clone();
            retry.as_object_mut().unwrap().remove("model");
            if let Some(model) = changed {
                retry["model"] = json!(model);
            }
            assert!(
                a.rpc(1, token, "message/submit", retry, true)
                    .await
                    .is_err()
            );
        }
        summary.execute_batch("ALTER TABLE conversations_fts RENAME TO unavailable")?;
        assert_eq!(
            a.rpc(1, token, "message/receipt", request.clone(), true)
                .await?["status"],
            "submitted"
        );
        assert_eq!(
            a.0.db
                .lock()
                .unwrap()
                .query_row("SELECT failure FROM agy_request", [], |r| r
                    .get::<_, String>(0))?,
            "desktop_read"
        );
        summary.execute_batch("ALTER TABLE unavailable RENAME TO conversations_fts")?;
        let mut duplicate = request.clone();
        duplicate["clientId"] = json!(Uuid::new_v4().to_string());
        assert_eq!(
            a.rpc(1, token, "message/submit", duplicate.clone(), true)
                .await?["status"],
            "busy"
        );
        assert_eq!(
            a.rpc(1, token, "message/receipt", duplicate.clone(), true)
                .await?["status"],
            "cancelled"
        );
        assert_eq!(
            a.rpc(1, token, "message/submit", duplicate, true).await?["status"],
            "cancelled"
        );
        summary.execute_batch("INSERT INTO conversations_fts VALUES('one',1,'测试文本','result','[[2,0]]','[[3,0]]',0,2,3);")?;
        // Neither a different project nor a mismatching step can confirm delivery.
        for mutation in [
            "UPDATE conversation_summaries SET project_id='other'",
            "UPDATE conversation_summaries SET project_id='p'; UPDATE conversations_fts SET user_body='different' WHERE chunk_index=1",
        ] {
            summary.execute_batch(mutation)?;
            assert_eq!(
                a.rpc(1, token, "message/receipt", request.clone(), true)
                    .await?["status"],
                "submitted"
            );
        }
        summary.execute_batch(
            "UPDATE conversations_fts SET user_body='测试文本' WHERE chunk_index=1",
        )?;
        // Force a failed confirmation before retrying the read, never the send.
        a.0.db.lock().unwrap().execute_batch("CREATE TRIGGER blocked BEFORE UPDATE ON agy_delivery BEGIN SELECT RAISE(ABORT,'busy'); END;")?;
        assert!(
            a.rpc(1, token, "message/receipt", request.clone(), true)
                .await
                .is_err()
        );
        assert_eq!(
            a.0.db
                .lock()
                .unwrap()
                .query_row("SELECT failure FROM agy_request", [], |r| r
                    .get::<_, String>(0))?,
            "receipt_write"
        );
        a.0.db
            .lock()
            .unwrap()
            .execute_batch("DROP TRIGGER blocked")?;
        assert_eq!(
            a.rpc(1, token, "message/receipt", request.clone(), true)
                .await?["status"],
            "confirmed"
        );
        assert_eq!(
            fs::read_to_string(api.with_extension("calls"))?,
            "send-message\n--as-user\n--model=pro\none\n测试文本\n"
        );
        let second = reg.issue("operator")?;
        let other = reg.claim(&second)?;
        let cases: Vec<Value> = serde_json::from_str(include_str!("../../fixtures/receipts.json"))?;
        for case in cases {
            if case["restart"] == true {
                delivery::init(&a.0.db.lock().unwrap())?;
            }
            let mut input = request.clone();
            if let Some(patch) = case["patch"].as_object() {
                input.as_object_mut().unwrap().extend(patch.clone());
            }
            if case["omitModel"] == true {
                input.as_object_mut().unwrap().remove("model");
            }
            let who = if case["otherDevice"] == true {
                other["token"].as_str().unwrap()
            } else {
                token
            };
            let result = a
                .rpc(1, who, case["method"].as_str().unwrap(), input, true)
                .await;
            if case["expected"] == "error" {
                assert!(result.is_err());
            } else {
                assert_eq!(result?["status"], case["expected"]);
            }
            let calls = fs::read_to_string(api.with_extension("calls"))?;
            assert_eq!(
                json!(calls.lines().filter(|s| *s == "send-message").count()),
                case["sends"]
            );
        }
        assert_eq!(
            a.0.db.lock().unwrap().query_row(
                "SELECT count(*) FROM agy_request WHERE created>0",
                [],
                |r| r.get::<_, i64>(0)
            )?,
            4
        );
        reg.revoke(op["id"].as_str().unwrap())?;
        assert!(
            a.rpc(1, token, "message/receipt", request, true)
                .await
                .is_err()
        );
        a.stop().await;
        worker.abort();
        assert!(!dir.join("agy.sock").exists() && !dir.join("agy-hook.sock").exists());
        Ok(())
    }
}
