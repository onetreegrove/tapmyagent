use super::*;
const CURRENT: &str = env!("CARGO_PKG_VERSION");

pub(super) async fn ensure_idle(c: &Config) -> Result<()> {
    let desktop = c.desktop();
    if desktop.running() && c.state.join("agy-enabled").exists() {
        let catalog = desktop.catalog()?;
        ensure!(
            !catalog["threads"]
                .as_array()
                .context("AGY 状态未知")?
                .iter()
                .any(|t| t["status"]["type"] == "active"),
            "AGY 任务进行中，请稍后升级"
        );
    }
    if c.shared.join("server.sock").exists() {
        tokio::time::timeout(Duration::from_secs(15), codex_idle(&c.shared))
            .await
            .context("Codex 状态检查超时")??;
    }
    Ok(())
}

async fn codex_idle(shared: &Path) -> Result<()> {
    use futures_util::{SinkExt, StreamExt};
    use tokio_tungstenite::tungstenite::Message;
    let mut socket = crate::codex::connect(shared).await?;
    let mut cursor = Value::Null;
    for id in 1..=500 {
        let q = if id == 1 {
            json!({"id":id,"method":"initialize","params":{"clientInfo":{"name":"tapmyagent_update","version":CURRENT}}})
        } else {
            json!({"id":id,"method":"thread/list","params":{"limit":100,"archived":false,"cursor":cursor}})
        };
        socket.send(Message::Text(q.to_string())).await?;
        let result = loop {
            let msg = socket.next().await.context("Codex 已断开")??;
            if !msg.is_text() {
                continue;
            }
            let reply: Value = serde_json::from_str(msg.to_text()?)?;
            if reply["id"] == id && reply["method"].is_null() {
                break reply.get("result").context("Codex 状态未知")?.clone();
            }
        };
        if id == 1 {
            socket
                .send(Message::Text(
                    json!({"method":"initialized","params":{}}).to_string(),
                ))
                .await?;
            continue;
        }
        for t in result["data"].as_array().context("Codex 列表无效")? {
            ensure!(
                t["status"]["type"].as_str().context("Codex 任务状态未知")? != "active",
                "Codex 任务进行中，请稍后升级"
            );
        }
        cursor = result["nextCursor"].clone();
        if cursor.is_null() || cursor == "" {
            return Ok(());
        }
    }
    bail!("Codex 任务过多，无法确认空闲")
}
