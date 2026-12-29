use crate::registry::valid_hex;
use anyhow::{Result, ensure};

use std::{
    os::unix::fs::{FileTypeExt, MetadataExt},
    path::{Path, PathBuf},
    time::Duration,
};
use tokio::{net::UnixStream, time::timeout};
use tokio_tungstenite::{
    WebSocketStream, client_async_with_config, tungstenite::protocol::WebSocketConfig,
};
pub(crate) fn socket(shared: &Path) -> Result<PathBuf> {
    let uid = unsafe { libc::getuid() };
    let link = shared.join("server.sock");
    ensure!(link.symlink_metadata()?.uid() == uid);
    let target = link.read_link()?;
    let dir = PathBuf::from(format!("/private/tmp/codex-daemon-{uid}"));
    ensure!(
        target.parent() == Some(&dir)
            && valid_hex(
                target.file_name().and_then(|s| s.to_str()).unwrap_or(""),
                64
            )
    );
    let folder = dir.symlink_metadata()?;
    let file = target.symlink_metadata()?;
    ensure!(
        folder.is_dir()
            && file.file_type().is_socket()
            && folder.uid() == uid
            && file.uid() == uid
            && (folder.mode() | file.mode()) & 0o077 == 0
    );
    Ok(target)
}
pub async fn connect(shared: &Path) -> Result<WebSocketStream<UnixStream>> {
    let config = WebSocketConfig {
        max_message_size: Some(48 << 20),
        max_frame_size: Some(48 << 20),
        ..Default::default()
    };
    let (ws, _) = timeout(Duration::from_secs(5), async {
        let sock = UnixStream::connect(socket(shared)?).await?;
        Ok::<_, anyhow::Error>(
            client_async_with_config("ws://localhost/rpc", sock, Some(config)).await?,
        )
    })
    .await??;
    Ok(ws)
}
