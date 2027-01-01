use crate::Result;
use serde::Deserialize;
use serde_json::Value;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", tag = "kind", deny_unknown_fields)]
pub(crate) enum Action {
    Status,
    Check,
    Settings,
    Install,
}

#[tauri::command]
pub(crate) async fn app_update(_app: tauri::AppHandle, action: Action) -> Result<Value> {
    #[cfg(target_os = "android")]
    return mobile::run(&_app, action).await;
    #[cfg(not(target_os = "android"))]
    {
        let _ = action;
        Err("请在 Android 正式包中检查更新")
    }
}

#[cfg(target_os = "android")]
mod mobile {
    use super::*;
    use crate::{android, feed};
    use serde_json::json;
    use std::{fs, path::PathBuf};
    use tokio::sync::Mutex;

    // Never trust a URL or digest returned by the WebView. Only a checked
    // offer can reach the installer, and a new check invalidates the last one.
    static OFFER: Mutex<Option<feed::Offer>> = Mutex::const_new(None);

    struct Download(PathBuf);
    impl Drop for Download {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.0);
        }
    }
    async fn fetch(app: &tauri::AppHandle, url: &str, limit: usize) -> Result<Download> {
        let path = android(app)
            .run_mobile_plugin_async::<String>("fetchUpdate", json!({"url":url,"limit":limit}))
            .await
            .map_err(|_| "下载失败，请检查 GitHub 连接和存储空间")?;
        Ok(Download(path.into()))
    }
    async fn metadata(app: &tauri::AppHandle, url: &str, limit: usize) -> Result<Vec<u8>> {
        let download = fetch(app, url, limit).await?;
        fs::read(&download.0).map_err(|_| "无法读取更新信息")
    }

    pub(super) async fn run(app: &tauri::AppHandle, action: Action) -> Result<Value> {
        let mut offer = OFFER.try_lock().map_err(|_| "正在处理更新")?;
        let info = android(app)
            .run_mobile_plugin_async::<Value>("updateStatus", json!({}))
            .await
            .map_err(|_| "无法读取当前版本")?;
        if matches!(action, Action::Status) {
            return Ok(info);
        }
        if info["enabled"] != true {
            return Err("仅正式包可在线更新");
        }
        match action {
            Action::Check => {
                *offer = None;
                let version = info["version"].as_str().ok_or("当前版本号无效")?;
                let code = info["code"].as_u64().ok_or("当前构建编号无效")?;
                let list = metadata(app, feed::LIST, feed::LIST_LIMIT).await?;
                let Some(release) = feed::latest(&list, version, feed::Target::Android(code))?
                else {
                    return Ok(Value::Null);
                };
                let bytes = metadata(app, &release.manifest_url(), feed::META_LIMIT).await?;
                let next = release.verify(&bytes)?;
                let preview = json!({"version": next.release.version, "code": next.release.code,"notes":next.notes});
                *offer = Some(next);
                Ok(preview)
            }
            Action::Settings => {
                if offer.is_none() {
                    return Err("请先检查更新");
                }
                android(app)
                    .run_mobile_plugin_async::<()>("updateSettings", json!({}))
                    .await
                    .map_err(|_| "无法打开系统安装来源设置")?;
                Ok(Value::Null)
            }
            Action::Install => {
                let next = offer.as_ref().ok_or("请重新检查更新")?;
                if info["allowed"] != true {
                    return Ok(json!({"permission":true}));
                }
                let package = fetch(app, &next.package_url(), feed::PACKAGE_LIMIT).await?;
                next.verify_package(fs::File::open(&package.0).map_err(|_| "无法读取安装包")?)?;
                android(app)
                    .run_mobile_plugin_async::<()>(
                        "installUpdate",
                        json!({
                            "path":package.0,"version":next.release.version,"code":next.release.code
                        }),
                    )
                    .await
                    .map_err(|_| "安装包身份或签名不匹配，或无法启动系统安装器")?;
                // The system installer reads the URI asynchronously.
                tauri::async_runtime::spawn(async move {
                    tokio::time::sleep(std::time::Duration::from_secs(3600)).await;
                    drop(package);
                });
                *offer = None;
                Ok(json!({"permission":false}))
            }
            Action::Status => unreachable!(),
        }
    }
}
