// The WebView specifies a project file, never a local destination. Only the
// native bridge can export the completed private copy to Android storage.
use super::*;
use base64::{engine::general_purpose::STANDARD, Engine as _};
use sha2::{Digest, Sha256};
use std::io::Write;

const LIMIT: u64 = 32 << 20;
const CHUNK: u64 = 1 << 20;
const INVALID: &str = "下载数据不完整或文件已变化，请重新打开文件";
const STORAGE: &str = "写入临时文件失败，请检查手机存储空间";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Request {
    profile: String,
    engine: Engine,
    thread: String,
    path: String,
    digest: Option<String>,
    #[cfg(target_os = "android")]
    #[serde(default)]
    choose: bool,
}

#[derive(Default)]
struct Transfer {
    offset: u64,
    version: Option<(u64, String)>,
    digest: Sha256,
}

impl Transfer {
    fn append(&mut self, v: Value, out: &mut impl Write) -> Result<u64> {
        let size = v["sizeBytes"]
            .as_u64()
            .filter(|n| *n <= LIMIT)
            .ok_or(INVALID)?;
        let rev = v["revision"]
            .as_str()
            .filter(|s| hex(s, 64))
            .ok_or(INVALID)?;
        if v["offset"] != self.offset
            || self.offset > size
            || self
                .version
                .as_ref()
                .is_some_and(|(n, r)| *n != size || r != rev)
        {
            return Err(INVALID);
        }
        let expected = (size - self.offset).min(CHUNK) as usize;
        let raw = v["dataBase64"]
            .as_str()
            .filter(|s| s.len() == expected.div_ceil(3) * 4)
            .ok_or(INVALID)?;
        let bytes = STANDARD.decode(raw).map_err(|_| INVALID)?;
        if bytes.len() != expected {
            return Err(INVALID);
        }
        out.write_all(&bytes).map_err(|_| STORAGE)?;
        self.digest.update(&bytes);
        self.version = Some((size, rev.to_owned()));
        self.offset += bytes.len() as u64;
        Ok(size)
    }
}

impl Client {
    async fn download(
        &self,
        req: &Request,
        out: &mut (impl Write + Send),
        mut progress: impl FnMut(u64, u64),
    ) -> Result<u64> {
        project::file_name(&req.path)?;
        let (route, method, cap, path) = match req.engine {
            Engine::Codex => (
                "/engines/codex",
                "activity/file",
                "activity.file",
                req.path.clone(),
            ),
            Engine::Agy => (
                "/engines/agy",
                "fs/readFile",
                "desktop.files",
                if req.path.starts_with('/') {
                    req.path.clone()
                } else {
                    format!("/__agy_project__/{}", req.path)
                },
            ),
        };
        if !self.project_access(req.engine, &req.thread, cap).await? {
            // Previous gateways only offer the bounded preview RPC.
            let file = self
                .project(
                    req.engine,
                    req.thread.clone(),
                    project::Query::File {
                        path: req.path.clone(),
                    },
                )
                .await?;
            if req.digest.as_ref().is_some_and(|d| file["digest"] != *d) {
                return Err(INVALID);
            }
            let bytes = STANDARD
                .decode(file["data"].as_str().ok_or(INVALID)?)
                .map_err(|_| INVALID)?;
            out.write_all(&bytes).map_err(|_| STORAGE)?;
            return Ok(bytes.len() as u64);
        }
        let mut state = Transfer::default();
        loop {
            let params = json!({"threadId":req.thread,"path":path,"download":{
                "offset":state.offset,"revision":state.version.as_ref().map(|(_,r)|r)
            }});
            let v = self
                .browse_rpc(route, method, params)
                .await
                .map_err(|err| {
                    if err == REJECTED {
                        "无法下载，请检查项目范围、文件是否变化及大小是否超过 32 MiB"
                    } else {
                        err
                    }
                })?;
            let size = state.append(v, out)?;
            progress(state.offset, size);
            if state.offset == size {
                if req
                    .digest
                    .as_ref()
                    .is_some_and(|d| *d != format!("{:x}", state.digest.finalize()))
                {
                    return Err(INVALID);
                }
                return Ok(size);
            }
        }
    }
}

#[cfg(target_os = "android")]
pub(crate) async fn save(
    app: tauri::AppHandle,
    state: &crate::Session,
    req: Request,
    progress: tauri::ipc::Channel<Value>,
) -> std::result::Result<Value, Value> {
    use std::fs::{self, File};
    use std::path::PathBuf;
    use tauri::Manager;
    static LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
    struct Temp(PathBuf);
    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.0);
        }
    }
    let _lock = LOCK
        .try_lock()
        .map_err(|_| read_failure("请先完成上一次下载"))?;
    let name = project::file_name(&req.path).map_err(read_failure)?;
    let client = state
        .lock()
        .await
        .client(&req.profile)
        .map_err(read_failure)?;
    let dir = app
        .path()
        .app_cache_dir()
        .map_err(|_| read_failure(STORAGE))?
        .join("downloads");
    fs::create_dir_all(&dir).map_err(|_| read_failure(STORAGE))?;
    let path = dir.join(uuid::Uuid::new_v4().to_string());
    let mut out = File::create_new(&path).map_err(|_| read_failure(STORAGE))?;
    let temp = Temp(path);
    let size = timeout(
        Duration::from_secs(180),
        client.download(&req, &mut out, |received, total| {
            let _ = progress.send(json!({"received":received,"total":total}));
        }),
    )
    .await
    .map_err(|_| read_failure(TIMEOUT))?
    .map_err(read_failure)?;
    out.flush().map_err(|_| read_failure(STORAGE))?;
    drop(out);
    state
        .lock()
        .await
        .check(Some(&req.profile))
        .map_err(read_failure)?;
    let _ = progress.send(json!({"ready":true}));
    crate::android(&app)
        .run_mobile_plugin_async::<Value>(
            "saveFile",
            json!({
                "path":temp.0,"name":name,"size":size,"choose":req.choose
            }),
        )
        .await
        .map_err(|_| read_failure("未能保存并校验文件，请检查可用空间或选择其他位置"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validate_before_writing_and_allow_empty_files() {
        let mut state = Transfer::default();
        let mut out = vec![];
        let valid = json!({"sizeBytes":2,"offset":0,"revision":"d".repeat(64),"dataBase64":"YWI="});
        for (field, bad) in [
            ("offset", json!(1)),
            ("sizeBytes", json!(LIMIT + 1)),
            ("revision", json!("")),
            ("dataBase64", json!("!@#$")),
            ("dataBase64", json!("YQ==")),
        ] {
            let mut v = valid.clone();
            v[field] = bad;
            assert_eq!(state.append(v, &mut out), Err(INVALID));
        }
        assert!(out.is_empty());
        let empty = json!({"sizeBytes":0,"offset":0,"revision":"a".repeat(64),"dataBase64":""});
        assert_eq!(state.append(empty, &mut out), Ok(0));
        assert_eq!(state.append(valid, &mut out), Err(INVALID));
        assert!(out.is_empty());
        for path in [
            "../file",
            "a/.secret",
            "a/..",
            "a/evil\u{202e}txt",
            "a/b\\c",
            "a/",
        ] {
            assert!(project::file_name(path).is_err());
        }
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_download() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let mut c = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"viewer"},"token":"b".repeat(64)
        }))
        .unwrap();
        let mut req = Request {
            profile: "test".into(),
            engine: Engine::Codex,
            thread: "files".into(),
            path: "file.bin".into(),
            digest: None,
            #[cfg(target_os = "android")]
            choose: false,
        };
        assert_eq!(req.profile, "test");
        let mut out = vec![];
        assert!(c.download(&req, &mut out, |_, _| {}).await.is_err());
        c.device["role"] = json!("operator");
        let mut expected = vec![123; CHUNK as usize];
        expected.extend_from_slice(&[0, 255]);
        req.digest = Some(project::file_digest(&expected));
        assert_eq!(c.download(&req, &mut out, |_, _| {}).await, Ok(CHUNK + 2));
        assert_eq!(out, expected);
        req.digest = Some(project::file_digest(b"old"));
        assert_eq!(
            c.download(&req, &mut Vec::new(), |_, _| {}).await,
            Err(INVALID)
        );
    }

    #[tokio::test]
    #[ignore = "run via bun smoke.ts"]
    async fn isolated_gateway_multiplex() {
        let port = std::env::var("TEST_CONTROL_PORT").unwrap();
        let pem = std::fs::read_to_string(std::env::var("TEST_PEM").unwrap()).unwrap();
        let client = Client::restore(json!({
            "address":format!("wss://127.0.0.1:{port}/"),"pem":pem,
            "device":{"id":"d".repeat(16),"role":"operator"},"token":"b".repeat(64)
        }))
        .unwrap();
        let other = client.clone();
        let route = "/engines/codex";
        let subscribe = |c: Client, thread: &'static str| async move {
            let mut s = c.open(route).await.unwrap();
            let reply = s
                .request("thread/resume", json!({"threadId":thread}))
                .await
                .unwrap();
            assert_eq!(reply["thread"]["id"], thread);
            let event = s.recv().await.unwrap();
            assert_eq!(event["params"]["threadId"], thread);
            assert_eq!(event["method"], "item/commandExecution/requestApproval");
            s
        };
        let (mut a, b) = timeout(Duration::from_secs(4), async {
            tokio::join!(
                subscribe(client.clone(), "mux-a"),
                subscribe(other.clone(), "mux-b")
            )
        })
        .await
        .unwrap();
        drop(b);
        client.probe();
        // A Pong (and no event from B) must reach the surviving subscription.
        assert_eq!(
            timeout(Duration::from_secs(2), a.recv()).await.unwrap(),
            Ok(Value::Null)
        );
        let history = |thread| other.call(route, "thread/turns/list", json!({"threadId":thread}));
        assert!(timeout(Duration::from_millis(30), history("mux-late"))
            .await
            .is_err());
        tokio::time::sleep(Duration::from_millis(120)).await;

        let mut expected = vec![123; CHUNK as usize];
        expected.extend_from_slice(&[0, 255]);
        let req = Request {
            profile: "test".into(),
            engine: Engine::Codex,
            thread: "mux-file".into(),
            path: "file.bin".into(),
            digest: Some(project::file_digest(&expected)),
            #[cfg(target_os = "android")]
            choose: false,
        };
        let mut out = vec![];
        let mut progress = vec![];
        let (size, chat) = timeout(Duration::from_secs(5), async {
            tokio::join!(
                client.download(&req, &mut out, |offset, _| progress.push(offset)),
                history("mux-chat")
            )
        })
        .await
        .unwrap();
        assert_eq!(chat.unwrap()["data"][0], "chat");
        assert_eq!(size, Ok(CHUNK + 2));
        assert_eq!(out, expected);
        assert_eq!(progress, [CHUNK, CHUNK + 2]);
        // The old tracker is pinned to the failed peer. Only the lost read
        // moved to its replacement. A revocation must prevent further reads.
        assert_eq!(a.recv().await, Err(INTERRUPTED));
        assert_eq!(history("mux-revoke").await, Err(REVOKED));
        assert!(matches!(client.open(route).await, Err(REVOKED)));
        assert!(matches!(client.open("/gateway").await, Err(REVOKED)));
    }
}
