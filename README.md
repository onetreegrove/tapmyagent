# TapMyAgent

TapMyAgent 让你从 Android 手机上查看和操作 Mac 上的 AI 编程助手。Codex 复用共享实例，Antigravity（AGY）支持读取桌面项目、查看历史，并在启用桌面扩展后继续空闲的普通项目会话。

**版本查询**　运行 `tapmyagent --version` 查看 Mac 网关版本。在 [GitHub Releases](https://github.com/onetreegrove/tapmyagent/releases) 查看已发布版本、下载文件和校验值。

[安装与分发](docs/release.md) · [RC 1 历史说明](docs/rc-1.md) · [隐私说明](docs/privacy.md) · [第三方许可](docs/third-party.md)

**AGY 额度** 在 Android 右上角点圆环可切换模型组、查看周额度、5 小时额度、重置时间和本机 Token 历史估算。额度来自 Mac 上的 [AGY CLI](https://antigravity.google/docs/cli/commands/usage/) 登录账号。需更新网关与 Android，使用操作设备。详见[部署和账号说明](server/README.md#agy-额度)。

**AGY 原生 Hook、自动化会话浏览和官方远控入口** 先更新网关与 Android，再在 Mac 上执行 `tapmyagent agy-hooks-enable` 并重新加载 AGY。需先开启桌面续聊。升级时保留设备数据库和证书，手机可沿用原配对。[功能与验收](docs/continuation.md)

输入框按网关返回的引擎能力显示候选。请同步升级网关和 Android，旧网关未声明的输入能力会隐藏。Codex 支持 `@关键词` 搜索项目文件、目录、已安装应用和插件，`$` 选择技能，已有会话中用 `/` 选择目标、审查或压缩。用 `!` 进入服务端 Shell。快捷短语和附件在加号菜单中，模型设置在输入框下方。AGY 可写会话支持 `@关键词` 补全项目路径、行首 `/` 补全技能名、动态工作流和自动化命令，选中后按文本发送。详见[AGY 输入补全](docs/continuation.md#输入补全)。

仓库名为 `tapmyagent`。Android 正式版使用 `com.tapmyagent.android`，预览版使用 `com.tapmyagent.android.preview`。新应用与旧版可同时安装，首次使用需重新配对，旧版的本地草稿和凭据不会自动迁移。

[引擎接入协议](docs/engine-protocol.md) · [服务端命令与配置手册](docs/server-guide.md) · [网关部署与验证](server-rs/README.md) · [架构与验收](docs/architecture.md) · [AGY 续聊协议](docs/continuation.md) · [P0 实测](docs/p0-continuation.md)

## 目录

| 路径 | 内容 |
| --- | --- |
| [android/](android/README.md) | Android Studio 工程、Compose 界面、协议客户端和单元测试 |
| [server-rs/](server-rs/README.md) | 默认 Rust 网关、CLI、Sidecar、Hook 及测试 |
| [server/](server/README.md) | 共享默认配置、原 Bun / Node / Python 实现及对照测试 |
| [docs/](docs/) | 双端设计、协议及实测记录 |
| [scripts/](scripts/) | 构建和测试入口，按脚本位置定位项目 |
| [tests/integration/](tests/integration/) | JVM 客户端与网关的跨端联调 |
| `artifacts/android/` | 本机保留的改名前历史 APK，不纳入 Git。TapMyAgent 预览版需从源码构建 |
| [legacy/](legacy/README.md) | 早期共享服务、CLI 实验与旧工具，仅供查阅 |

## 配置与安装

网关与 Android 使用同一份 [server/config.json](server/config.json)。开发机可创建未纳入版本管理的 `server/config.local.json`，只写需要覆盖的字段。Android 可直接填写任意有效 WSS 端口。若更换使用私有证书的主机，更新证书信任配置并重新构建预览版。首次安装请在仓库根目录执行 `./scripts/setup-server.sh`。已有 TapMyAgent 安装请使用[原地迁移与回退](server-rs/INSTALL.md#从原-python-管理工具切换到-rust)，保留原设备和回执。

安装后，在 Mac 上用 `~/.local/bin/tapmyagent status` 查看状态。用 `~/.local/bin/tapmyagent start` 启动网关，或用 `~/.local/bin/tapmyagent install` 启动并启用登录自启。连接手机时，按[配对说明](docs/server-guide.md#用现有网关配对)选择操作或只读权限。

[持续集成](.github/workflows/ci.yml)分别检查 Android 与服务端，不使用真实桌面或设备凭据。`legacy/` 仅供查阅，已从 Git 归档、安装和 CI 触发路径中排除。

## 本机开发

从项目根目录执行。安卓脚本默认用本机离线依赖，服务端使用 Rust。JVM 联调的测试驱动使用 Bun，版本与 [CI 配置](.github/workflows/ci.yml) 的 `BUN_VERSION` 保持一致，旧版对照测试还需 Python 3.13。Android Studio 直接打开 `android/`。

```bash
python3 -B scripts/check-docs.py  # 仅检查本地文档链接和命令名
./scripts/android.sh            # 单元测试和预览 APK
./scripts/test.sh server        # Rust 后端测试
./scripts/test.sh integration   # 合成桌面会话，验证网关写入和回执
./scripts/test.sh desktop       # 真实桌面回归，含 Codex 临时只读会话
```

单独运行 `./scripts/test.sh` 可执行双端单元测试。传入 Gradle 参数可以单独构建，例如 `./scripts/android.sh --offline :app:assemblePreview`。新生成的 APK 位于 `android/app/build/outputs/apk/preview/app-preview.apk`，不会覆盖历史安装包。

联调使用回环 TLS、临时设备记录和本机已有的共享服务证书。测试类路径由当前 Android 工程导出，测试信任库从安卓预览版公钥证书临时生成。真实桌面回归还需要本机已有的隔离样本和 Codex 共享实例。如果没有已加载会话，测试会创建临时只读 Codex 会话，验证应用候选后取消订阅。两项联调均不会向真实模型提交消息。设置 `TAPMYAGENT_TEST_BACKEND=reference` 可用同一组命令验证旧网关。

## 工具与运行数据

- 本机使用 JDK 21、Android SDK 37、Gradle 9.6.1。离线工具链默认位于 `~/Library/Developer/TapMyAgent`，包括 SDK、Gradle、依赖缓存和 `android-home` 下的预览版签名。若目录不存在，脚本可沿用原有的 `~/Library/Developer/MobileAgentProxy`。可用 `TAPMYAGENT_DEV_HOME` 显式指定工具链目录，用 `TAPMYAGENT_GRADLE` 指定 Gradle 可执行文件。缺少本机 Gradle 时会使用工程内的 Wrapper。
- 其他开发机需准备 JDK 和 SDK，先执行 `./scripts/android.sh :app:testDebugUnitTest :app:assemblePreview` 获取依赖，需要联调时在 `server/` 执行 `bun install --frozen-lockfile`。覆盖安装必须使用相同签名。
- 网关的运行文件与设备授权保存在 `~/Library/Application Support/TapMyAgent`。改动源码不会自动替换已安装的服务，旧版用户请先阅读[切换说明](server-rs/INSTALL.md)。
- 私钥、签名库、真实数据库和登录配置保留在项目外。不要把项目目录作为公开站点发布。

## 致谢

感谢 [hebo6](https://github.com/hebo6) 和所有贡献者开源 [Codex Android](https://github.com/hebo6/codex-android)。TapMyAgent 的 Android 客户端基于该项目开发，沿用了它的 Jetpack Compose 界面和 Codex app-server 通信实现，并在此基础上增加了 Mac 网关配对和 Antigravity 会话支持。

上游项目采用 [Apache License 2.0](android/LICENSE)。

推送 `vX.Y.Z` 或 `vX.Y.Z-rc.N` 标签后，[Actions](https://github.com/onetreegrove/tapmyagent/actions/workflows/ci.yml) 自动测试并发布 Android APK、Mac ARM64 与 Intel PKG。手动运行只演练。见[分发指南](docs/release.md)和[下载页](https://github.com/onetreegrove/tapmyagent/releases)。
