# TapMyAgent 分发与验收

## 使用者安装

先在 [GitHub Releases](https://github.com/onetreegrove/tapmyagent/releases) 确认版本、平台和 SHA-256。仓库为私有时，仅有仓库访问权限的用户能下载。标有 internal 的产物只用于工程验收。从 0.2.0-rc.2 起，Android 支持系统信任的证书，也支持首次配对时人工核对并固定自签名证书。不要把私钥、设备令牌或配对码放到下载页。

1. 在 Mac 上准备可由手机访问的地址和匹配该地址的证书。建议在受控的局域网或 VPN 内使用。证书的域名必须能在 Mac 上解析到可绑定的本机地址。新安装可以将 tlsDirectory 指向尚不存在的专用目录，由分发版 setup 自动创建 825 天有效的自签名证书。已有目录不会自动改写。使用自备证书时，把服务器证书放在 tls.pem 的最前面，后接中间证书。私钥单独放在 tls.key。两者必须属于当前用户且权限为 600。
2. 从本仓库 Releases 下载匹配 CPU 架构的 Mac PKG 并核对 SHA256SUMS。当前 PKG 未做 Developer ID 签名或公证，macOS 可能阻止安装。请确认来源，不要关闭系统安全保护。安装器只放置命令行程序，不运行安装脚本，不配置登录项，不修改已有用户服务。后续命令使用已登录桌面的普通用户执行。
3. 在自己的工作目录中创建 config.local.json。将示例域名和证书目录替换为自己的值。Codex 需要可用的本地共享实例，AGY 需要受支持的桌面版本。

```json
{
  "host": "gateway.example.org",
  "port": 8393,
  "tlsDirectory": "~/Library/Application Support/TapMyAgentTLS"
}
```

```sh
/usr/local/libexec/tapmyagent/tapmyagent setup "$PWD/config.local.json"
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
~/.local/bin/tapmyagent pair --read-only
```

4. 在 Android 端添加网关，填写自己的 WSS 根地址，例如 `wss://gateway.example.org:8393`，输入 Mac 刚生成的配对码。若弹出证书确认窗口，请在 Mac 终端逐组核对 SHA-256 指纹，全部一致才继续。旧网关可运行 `openssl x509 -in "$HOME/Library/Application Support/TapMyAgent/server/mac-public.pem" -noout -fingerprint -sha256` 查看。首次配对成功后按网关保存指纹，重连时拒绝变更。证书更新后请先确认变更来源，保留草稿并撤销旧授权，再删除本机记录并重新配对。先验证只读列表。需要操作权限时，由 Mac 持有人生成操作配对码。配对码只使用一次，过期后重新生成。
5. 需要登录自启时执行 `~/.local/bin/tapmyagent install`。用 `devices` 列出设备，用 `revoke ID` 撤销指定设备。仅暂停使用请执行 `stop`。执行 `uninstall` 会撤销设备配对，请先确认。

已有用户不要再次执行 setup。PKG 更新的是系统工具副本，个人服务仍使用原程序。确认安装目录中的 config.local.json 显式设置了 host，且证书仍匹配，再从仓库执行 `bash scripts/upgrade-local.sh /usr/local/libexec/tapmyagent/tapmyagent`。详见[升级和回滚](server-guide.md)。首次安装固定本机证书，后续证书更新需同步维护安装目录中的 mac-public.pem。切换前备份旧证书及匹配的密钥，在维护窗口内停止服务、完成替换、再运行 doctor 和 start。不要运行中单独替换其中一个文件。

## 维护者构建

本轮版本见 [RC 1](rc-1.md)。请在 Bash 执行下列命令，归档对应的[第三方许可清单](third-party.md)。单元测试失败或跳过、Lint 错误及非版本类警告会阻止 Android 验收。

从干净工作区根目录执行。Mac 需要 Xcode 命令行工具及 Rust。Android 使用 JDK 21、SDK 37 和 Build Tools 36.0.0。内部制品位于 artifacts/distribution/internal，不能直接公开分发。

```sh
bash scripts/build-mac-release.sh
python3 scripts/release-notices.py Mac
bash scripts/package-mac.sh internal
source scripts/environment.sh
bash scripts/android.sh -I "$PWD/scripts/release-dependencies.gradle" :app:exportReleaseDependencies :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
python3 scripts/check-android-rc.py
python3 scripts/release-notices.py Android
bash scripts/package-android.sh internal
bash scripts/package-android.sh rehearsal
```

Mac 分发构建使用 distribution 特性，默认地址为回环地址，首次安装必须提供 host 和 tlsDirectory。普通源码构建保留预览版固定证书要求。分发脚本检查包内程序、开发路径、预览证书和重复安装拒绝。Android rehearsal 生成一次性临时测试密钥，签名、验签并对比证书指纹后删除临时文件，不能用作正式签名。

## GitHub 云端发布

在 [TapMyAgent checks](https://github.com/onetreegrove/tapmyagent/actions/workflows/ci.yml) 选择 Run workflow，分支用 main，填写演练标签，格式为 `vX.Y.Z-rc.N`。请将 X、Y、Z、N 换成数字。命令行演练前将实际标签赋给 REHEARSAL_TAG。手动演练会签署 APK，但不创建 Tag、草稿或 Release。可在运行页下载 release-bundle，保留七天。

```sh
gh workflow run ci.yml --ref main -f rehearsal_tag="${REHEARSAL_TAG:?请先设置演练标签}"
```

确认变更已合入 main，并选择高于已分发版本的新标签。下面的命令会**真正发布**正式版本。请单独设置 RELEASE_TAG，正式版格式为 `vX.Y.Z`，预览版格式为 `vX.Y.Z-rc.N`，后者会标记为 Pre-release。不要在待发布提交中使用跳过 CI 的标记。

```sh
git switch main
git pull --ff-only origin main
python3 scripts/release.py validate "${RELEASE_TAG:?请先设置发布标签}" &&
  git tag "$RELEASE_TAG" &&
  git push origin "refs/tags/$RELEASE_TAG"
```

- 只有在 main 历史中的提交才应发布。推送前请检查当前 HEAD 与目标提交相符。不要移动、复用或覆盖已发布的标签。普通分支推送和 PR 不读取发布密钥。
- 版本仅在云端临时检出目录中写入。两端版本均去掉开头的 v。Android 版本码为 `((X × 1000 + Y) × 1000 + Z) × 100 + 阶段号`。RC 使用 1 至 98，正式版用 99。Y 和 Z 不超过 999，最终版本码需大于 35 且不超过 2100000000。不要分发比后续正式版更高的演练版本。
- Android 在 Ubuntu 构建，两个 Mac 包分别在原生 arm64、x86_64 运行器构建。测试、APK 验签、PKG 解包、许可收集和校验全部通过后，工作流生成更新日志和 SHA256SUMS。日志取上个正式版本后的最近 50 条非合并提交，提交标题不要包含敏感内容。
- 发布任务先创建草稿并上传全部附件，成功后再发布。失败时先检查 Actions 日志及 Releases 的草稿，核对附件是否齐全。不要将不完整草稿发布，也不要覆盖已发布资产。发布需要 Actions 的 contents: write 权限，仅发布任务申请该权限。

### Android 密钥维护

本项目已完成一次性初始化。固定凭据保存在仓库 Actions Secret `TMA_ANDROID_SIGNING`。公钥证书指纹保存在 `android/release-signer.sha256`，签名前后都要匹配。签名任务在临时目录还原密钥，任务结束清理。密钥缺失或指纹不符会停止流程。

初始化机器的备份目录为 `~/.local/share/tapmyagent/release-keys/`。其中的 release.p12 和 password 都是敏感文件。请在受控位置加密备份，禁止放入代码、制品或日志。若仓库密钥被删除，在有原始备份的机器上执行 `source scripts/environment.sh` 和 `python3 scripts/android-release-key.py provision`。脚本拒绝覆盖现有 Secret，已固定证书后不会自动生成替换密钥。限制可写入仓库、工作流和发布标签的人员。

## 应用内更新

客户端匿名读取本仓库最近 30 条 GitHub Releases，需要仓库公开且网络能访问 GitHub API 和发布附件。不会发送配对凭据。正式版只接受正式版，RC 可升级到更高的 RC 或正式版。预览版与调试版不参与。两个平台都只接受比本机版本高的签名清单。旧版本需先手动覆盖升级一次。

- Android 正式分发包在启动时检查，也可以从任务中心 → 连接诊断 → 系统通知设置下方点「检查更新」。确认后下载并校验 APK、版本、包名和安装证书。首次安装需按系统提示允许此来源安装应用，然后再次检查更新。最终安装由系统确认。不要卸载旧版本。
- Mac 个人网关启动 90 秒后检查，此后每 24 小时检查一次。发现新版会写入网关日志并尝试发送系统通知。执行 `tapmyagent update --check` 可立即检查，执行 `tapmyagent update` 才会下载并切换。升级前请结束当前任务，升级期间不要发起新任务。发现活动任务或待确认回执时退出，空闲后重新执行。升级只替换个人网关，保留配置、配对、证书和上一版程序。启动和健康检查失败时尝试自动恢复，必要时用 `tapmyagent status` 核对。
- CI 在组装后用仓库 Secret `TMA_UPDATE_KEY` 对清单原始 UTF-8 字节做 RSA SHA-256 签名，并用 `android/app/src/main/res/raw/update_public.pem` 验证。发布的 update.json 包含 Base64 编码的 payload 与 signature。该签名独立于 Android 应用签名及 Apple Developer ID。私钥须离线备份，切勿提交。更换信任公钥前需向旧客户端交付兼容过渡版本。无 Tag 的手动演练只生成构件。

### 版本输入与产物核对

本地 Android 构建读取 `android/release-version.json`，仓库内的版本仅用于开发。发布时以标签为准，在临时检出中执行 `python3 scripts/release.py prepare "$TAG"` 同步 Android 版本文件和 Rust 包版本。打包时导出 TAG，让 `scripts/package-android.sh` 比对 APK 内的名称、版本码和标签。更新清单使用同一版本计算规则。

需要验证构建链变化时，可运行 `bash tests/version-builds.sh` 在临时目录构建 RC 和稳定版并用一次性证书演练。该命令不会发布产物。
