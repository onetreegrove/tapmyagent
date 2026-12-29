# TapMyAgent 分发与验收

## 使用者安装

先确认下载页上的版本、平台和 SHA-256。标有 internal 的产物只用于工程验收。正式 Android 包使用系统信任的证书，无法连接只在预览版内固定的开发自签证书。不要把私钥、设备令牌或配对码放到下载页。

1. 在 Mac 上准备可由手机访问的地址和匹配该地址的证书。建议在受控的局域网或 VPN 内使用。证书的域名必须能在 Mac 上解析到可绑定的本机地址。把服务器证书放在 tls.pem 的最前面，后接中间证书。私钥单独放在 tls.key。两者必须属于当前用户且权限为 600。
2. 安装匹配 CPU 架构、通过签名和公证的 Mac PKG。安装器只放置命令行程序，不运行安装脚本，不配置登录项，不修改已有用户服务。后续命令使用已登录桌面的普通用户执行。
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

4. 在 Android 端添加网关，填写自己的 WSS 根地址，例如 `wss://gateway.example.org:8393`，输入 Mac 刚生成的配对码。先验证只读列表。需要操作权限时，由 Mac 持有人生成操作配对码。配对码只使用一次，过期后重新生成。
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

CI 在推送和拉取请求时执行检查。手动启动 TapMyAgent checks 才会上传内部制品至该工作流，保留七天。CI 不读取正式签名凭据，不创建公开 Release。

## 正式签名与发布关卡

- Android 从未签名 release APK 开始。由密钥管理服务注入 ANDROID_KEYSTORE_FILE、ANDROID_KEY_ALIAS、ANDROID_KEYSTORE_PASSWORD、ANDROID_KEY_PASSWORD、ANDROID_SIGNER_SHA256。最后一项是独立确认的签名证书 SHA-256，64 个十六进制字符。运行 `bash scripts/package-android.sh signed`。不要混用 Gradle 的 releaseSigning 参数。核对 versionCode 高于已分发版本，并用同一正式签名完成升级验收。
- Mac 设置 MAC_APP_IDENTITY 和 MAC_INSTALLER_IDENTITY，分别为同一团队的 Developer ID Application 与 Developer ID Installer 完整身份名，执行 `bash scripts/package-mac.sh signed`。使用 NOTARY_PROFILE 指定已配置的钥匙串资料，确认允许向 Apple 提交后，在仓库根目录执行 `bash scripts/notarize-mac.sh --submit 已签名的文件名.pkg`。只传文件名。装订公证结果后重新核对校验文件。
- 在 artifacts/distribution/signed 下对每个制品执行 `shasum -a 256 -c 文件名.sha256`。同步保存构建提交、版本、架构、签名指纹和测试报告。Android 混淆映射与调试信息只保存在受控位置。
- 发布前还需核对开源许可、隐私说明和支持渠道，完成真机、真实 AGY 写入与稳定性验收。任何一项未通过都不应把内部制品宣布为正式版本。
