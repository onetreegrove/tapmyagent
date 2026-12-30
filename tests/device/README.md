# Android 设备验收

从仓库根目录执行，需要 macOS、ADB、Node 22.13 以上、JDK 21、Android SDK 及本机已缓存的 Gradle 依赖。

```sh
cargo build --release --locked --manifest-path server-rs/Cargo.toml
bash tests/device/build.sh
adb devices -l
node tests/device/run.mjs SERIAL_1 SERIAL_2
```

至少指定一个已授权的测试设备序列号。可通过 TMA_BINARY 指定 Rust release 程序的绝对路径。验收包使用临时自签证书，仅信任测试回环地址，证书两天有效。证书到期须重新执行 build.sh。普通构建没有 deviceQa 变体。

脚本启动临时 HOME 和独立 Rust 进程，仅启用合成 AGY 数据，给每台设备单独生成一次性只读配对码。每台设备通过 ADB 正向端口和本地中继连接，同一批测试并发执行。每个方向按读到的数据块延迟 50 毫秒，断流只作用于测试中继。不会切换整台设备的网络或读取真实会话。

- 首次启动后读取两页列表，逐页加载千回合历史，保存中文草稿，强制断流 4.3 秒，等待自动重连并重新读取目录。
- 停止测试进程并重新启动，核对进程号变化、原配对和草稿恢复。
- 首台设备额外启动主界面，用同一任务栈内的全屏 Activity 触发主界面停止。保持断流直到五次重试耗尽，再恢复链路并返回主界面。此测试覆盖 Activity 生命周期，无法代替锁屏、系统休眠或厂商后台管理测试。

结束时移除本次安装的 com.tapmyagent.android.deviceqa 和本次创建的 ADB 转发。运行前若已存在该包则退出。此包只用于本地测试，不应发布。

## 2026-12-29 MuMu Android 12L 验收记录

使用本机部署的 Rust 0.2.0-alpha.2 同版二进制，在隔离目录启动测试服务。两个 API 32 模拟器并发读取 500 条合成会话中的前两页、完整加载 1,000 回合并检查 ID 无重复。合成数据不需要 AGY 模型。

修复前，两台设备均在首次断流恢复时超出 42 秒等待上限。单独复现发现 TLS 握手提前关闭时 Conscrypt 抛出由 EOFException 引起的 SSLHandshakeException，被误判为永久错误。修复将直接由无下层原因的 EOFException 引起的握手异常纳入原有有限重试。证书、主机身份和鉴权拒绝仍不重试。

修复后，完整历史场景中的两台设备各自动重试 3 次，从中断开始到恢复连接分别为 8.324 和 8.259 秒（含 4.3 秒断流）。进程重建后均成功读取原账号配对与中文草稿。首台设备主界面停止后重试 5 次，在恢复链路并返回主界面后重新读取列表。两台均移除测试包及 ADB 转发。

主模拟器另使用原配对预览版从 test.27 保留数据升级至 test.28，首次安装时间未变，冷启动耗时 710 毫秒，确认应用 UID 建立两条连接至网关端口。仅统计本轮启动，未覆盖实体设备锁屏、移动网络、VPN 切换和厂商省电策略。

## RC 版本升级

选择通过本机转发连接的专用模拟器。先确认所有 Android 用户均无同名安装或保留记录。下列示例使用内部版 34 和 35，正式包与 QA 包各有独立的验证范围。请从仓库根目录用 Bash 执行。

### 正式包安装路径

```bash
source scripts/environment.sh
dir=artifacts/distribution/internal
python3 tests/device/release-install.py "$SERIAL" \
  "$dir/TapMyAgent-Android-0.1.6-internal.apk" \
  "$dir/TapMyAgent-Android-0.1.6-rc.1-internal.apk"
```

脚本核对 SHA-256、包名及版本递增，用同一把一次性密钥签名。通过启动界面、进程号、安装时间和 UID 检查全新安装、覆盖安装、强停恢复及卸载重装。只处理本次新装的正式包，不写入网关地址和配对信息。要求模拟器可使用 UIAutomator 且未锁屏。

### 携带数据的 QA 包升级

先按上方步骤构建当前 deviceQa 包，再执行以下步骤。旧包必须使用同一张临时证书，构建两版之间不要再运行 build.sh。

```bash
set -euo pipefail
source scripts/environment.sh
old=$(mktemp -d /private/tmp/tma-old-qa.XXXXXXXX)
trap 'rm -rf "$old"' EXIT
git archive c9f5424 android scripts/android.sh scripts/environment.sh tests/integration/classpath.gradle server/config.json | tar -xf - -C "$old"
mkdir -p "$old/artifacts/device/res/raw"
cp artifacts/device/res/raw/qa_gateway.pem "$old/artifacts/device/res/raw/"
(cd "$old" && bash scripts/android.sh --offline -PdeviceQa=true :app:assembleDeviceQa)
TMA_BINARY="$PWD/artifacts/mac-build/release/tapmyagent" \
TMA_PREVIOUS_QA="$old/android/app/build/outputs/apk/deviceQa/app-deviceQa.apk" \
node tests/device/run.mjs "$SERIAL_1" "$SERIAL_2"
```

旧包负责配对、读历史、保存草稿及断流。测试进程停止后由新版覆盖安装并读取同一配对、目录和草稿。省略 TMA_PREVIOUS_QA 可单测当前版本的断流与进程重建。

## RC 2 自签名证书

当前 deviceQa 只信任系统根证书。构建生成的 qa_gateway.pem 用于对照指纹，不再作为信任锚。首次配对先验证错误指纹被拒绝，再走 ServerEditorViewModel 的确认流程，与测试证书独立计算的 SHA-256 比对后确认。随后验证断线和重启恢复。测试旧 QA 包覆盖升级时，旧包依赖内置证书且没有保存指纹，需保持旧版测试信任配置或在新版重新配对。

2026-12-29，在 MuMu API 32 上验证 0.2.0-rc.1 覆盖升级到同签名 0.2.0-rc.2。独立网关使用新安装流程自动生成 TLS 身份。正式包界面显示的指纹与 Mac 证书一致，取消后一次性配对码仍在，确认后只生成一条只读设备记录。强停应用后在原地址、端口使用另一张证书，重开应用时握手失败，替换后的网关没有收到 HTTP 授权头。测试未操作用户的真实配对记录。

### 用现有签名 APK 验收覆盖升级

仅在没有该包及残留数据的专用本地模拟器执行。第四个参数取自可信发布记录中的签名证书 SHA-256，使用 64 位小写十六进制。脚本验证两包签名、包名和版本递增，遇到本应用更新提示时选择「稍后」，结束后清理本次安装。省略第四个参数时仍使用临时签名的内部包流程。

```sh
source scripts/environment.sh
python3 tests/device/release-install.py "$SERIAL" "$OLD_APK" "$NEW_APK" "$SIGNER_SHA256"
```
