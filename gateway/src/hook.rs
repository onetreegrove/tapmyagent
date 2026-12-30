// The hook process must never expose prompts, arguments or transcript contents.
use anyhow::{Result, ensure};
use serde_json::{Value, json};
use std::{
    os::unix::fs::{FileTypeExt, MetadataExt},
    path::Path,
    time::Duration,
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::UnixStream,
    time::timeout,
};

fn id(raw: &Value) -> Option<&str> {
    raw.as_str().filter(|s| {
        (1..=96).contains(&s.len())
            && s.as_bytes()[0].is_ascii_alphanumeric()
            && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
    })
}
fn label(raw: &Value) -> Option<&str> {
    raw.as_str().filter(|s| {
        (1..=96).contains(&s.len())
            && s.bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
    })
}
fn frame(input: &Value, base: &Path) -> Option<Value> {
    let thread = id(&input["conversationId"])?;
    let root = id(&input["rootConversationId"])?;
    let logs = base
        .join("antigravity/brain")
        .join(thread)
        .join(".system_generated/logs");
    let path = input["transcriptPath"].as_str()?;
    if !["transcript_full.jsonl", "transcript.jsonl"]
        .iter()
        .any(|file| logs.join(file).to_str() == Some(path))
    {
        return None;
    }
    let event = input["hookEventName"].as_str()?;
    let mut output = json!({"id":thread,"root":root,"event":event,"idle":event=="Stop" && input["fullyIdle"]==true});
    match event {
        "SessionStart" => {}
        "PreInvocation" | "PostInvocation" => {
            let n = input["invocationNum"].as_f64()?;
            if n.fract() != 0. || !(0.0..=9007199254740991.0).contains(&n) {
                return None;
            }
            output["num"] = json!(n as u64);
        }
        "PreToolUse" | "PostToolUse" => {
            if let Some(name) = label(&input["toolCall"]["name"]) {
                output["tool"] = json!(name)
            }
        }
        "Stop" => {
            if let Some(reason) = label(&input["terminationReason"]) {
                output["reason"] = json!(reason)
            }
        }
        _ => return None,
    }
    Some(output)
}
async fn exchange(dir: &Path, base: &Path) -> Result<Value> {
    crate::private(dir, true)?;
    ensure!(dir.join("agy-enabled").exists() && dir.join("agy-hooks-enabled").exists());
    let path = dir.join("agy-hook.sock");
    let meta = path.symlink_metadata()?;
    ensure!(
        meta.file_type().is_socket()
            && meta.uid() == unsafe { libc::getuid() }
            && meta.mode() & 0o077 == 0
    );
    let mut input = Vec::new();
    const MAX: u64 = 4 << 20;
    ensure!(
        tokio::io::stdin()
            .take(MAX + 1)
            .read_to_end(&mut input)
            .await?
            <= MAX as usize
    );
    let Some(clean) = frame(&serde_json::from_slice(&input)?, base) else {
        return Ok(json!({}));
    };
    timeout(Duration::from_millis(1800), async {
        let mut socket = UnixStream::connect(path).await?;
        socket.write_all(format!("{clean}\n").as_bytes()).await?;
        let mut reply = String::new();
        BufReader::new(socket.take(65536 * 4 + 1))
            .read_line(&mut reply)
            .await?;
        ensure!(reply.ends_with('\n') && reply.encode_utf16().count() <= 65536);
        Ok(serde_json::from_str(&reply)?)
    })
    .await?
}
pub async fn run(dir: &Path, base: &Path) {
    let result = exchange(dir, base).await.unwrap_or_else(|_| json!({}));
    println!("{result}");
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn strict_frame() {
        let mut data = json!({"conversationId":"one","rootConversationId":"one","hookEventName":"PreInvocation","invocationNum":1,
 "transcriptPath":"/tmp/antigravity/brain/one/.system_generated/logs/transcript_full.jsonl","lastUserInput":"private"});
        let clean = |d: &Value| frame(d, Path::new("/tmp"));
        assert_eq!(
            clean(&data),
            Some(json!({"id":"one","root":"one","event":"PreInvocation","num":1,"idle":false}))
        );
        data["invocationNum"] = json!(-1);
        assert!(clean(&data).is_none());
        data["hookEventName"] = json!("Stop");
        data["terminationReason"] = json!("private text");
        assert_eq!(
            clean(&data),
            Some(json!({"id":"one","root":"one","event":"Stop","idle":false}))
        );
        data["conversationId"] = json!("../one");
        assert!(clean(&data).is_none());
    }
}
