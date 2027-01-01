# TapMyAgent Android 内部测试

请使用支持 ARM64 的 Android 设备。构建声明最低 API 24，已验证环境为 Android 12L 模拟器，其他机型和系统版本仍需测试。连接 Mac 需要运行 TapMyAgent 网关。本轮联调使用 macOS 网关 0.2.0-rc.4。

文件名含 `-internal` 的发布演练包使用独立包名 `com.tapmyagent.client.candidate` 和一次性证书，不提供应用内更新。请只在隔离设备上演练，不能用它覆盖正式包。不同批次的临时证书不通用。

1. 从可信渠道取得安装包和校验清单。如使用 ZIP，请先核对外部摘要并解压。在交付目录运行 `shasum -a 256 -c SHA256SUMS` 检查包内文件。APK 版本、源码提交或工作区摘要和签名指纹见 `build.json`。有 Android SDK 时可用 `apksigner verify --verbose --print-certs 文件名.apk` 核对签名，指纹以项目单独提供的记录为准。
2. 安装唯一的 APK。正式签名候选包名为 `com.tapmyagent.client`，与原 Kotlin 版及调试预览版独立。首次使用需重新配对。升级时直接覆盖安装，不要先卸载或清除数据。若系统提示签名冲突或版本过低，请停止安装并核实来源。
3. 在 Mac 运行 `~/.local/bin/tapmyagent pair --read-only`，在手机「连接网关」中填写网关地址和一次性配对码。自签名网关还需粘贴从该 Mac 取得的公开证书。只读授权仅可查看 AGY。访问 Codex 或操作任务需使用操作码。
4. 设备可信时可勾选加密保存。切回应用后核对最新状态，后台不保证持续连接或推送。回执未知时先核对原会话，不要重复提交。

停止使用时请移除手机上的配对并在 Mac 撤销设备。详见 PRIVACY.md。第三方依赖及其许可文本见 THIRD_PARTY.md 和 NOTICES.txt。
