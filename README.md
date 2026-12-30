# TapMyAgent

在 Android 手机上查看和继续 Mac 上的 AI 编程会话。手机通过 WSS 连接 Mac 网关，代码、引擎和账号留在 Mac 上。

[下载发布版](https://github.com/onetreegrove/tapmyagent/releases) · [安装与分发](docs/release.md) · [服务端手册](docs/server-guide.md) · [项目路线图](docs/roadmap.md) · [隐私说明](docs/privacy.md)

| 引擎 | 手机上可以做什么 | Mac 端要求 |
| --- | --- | --- |
| Codex | 查看和继续会话、搜索项目文件、使用技能和 Shell | 可用的 Codex 共享实例 |
| Antigravity（AGY） | 浏览项目、历史和自动化会话，继续空闲的普通项目会话 | 受支持的 AGY 桌面版，续聊需启用扩展 |

## 快速开始

**已有网关**可直接跳到[手机配对](#手机配对)。升级时请先看[升级与迁移](#升级与迁移)，不要重复执行 `setup`。

### 首次安装

1. 从 [GitHub Releases](https://github.com/onetreegrove/tapmyagent/releases) 下载 Android APK 和匹配 Mac 芯片的 PKG（ARM64 或 Intel），核对 `SHA256SUMS` 后安装。当前 PKG 尚未进行 Developer ID 签名和公证，请确认来源并保留系统安全保护。
2. 在受控局域网或 VPN 内，准备手机能访问的 Mac 地址。按[安装指南](docs/release.md#使用者安装)在工作目录创建 `config.local.json`，设置主机名、端口和证书目录。
3. 在该目录用已登录 Mac 桌面的普通用户执行以下命令。PKG 只安装命令行工具，这一步会配置并启动个人网关。

```sh
/usr/local/libexec/tapmyagent/tapmyagent setup "$PWD/config.local.json"
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
```

如需登录时自动启动，执行 `~/.local/bin/tapmyagent install`。

### 手机配对

在 Mac 上按需要选择一条命令，生成一次性配对码。

| 需要的权限 | Mac 命令 |
| --- | --- |
| 只查看 AGY，不能发消息或访问 Codex | `~/.local/bin/tapmyagent pair --read-only` |
| 使用 Codex 或操作 AGY | `~/.local/bin/tapmyagent pair` |

在 Android 侧边栏添加服务器，填写名称、WSS 根地址（如 `wss://gateway.example.org:8393`）和配对码。地址和端口应与网关配置一致。若出现自签名证书确认窗口，请逐组核对 Mac 终端显示的 SHA-256 指纹，完全一致后再继续。连接后先确认能看到预期的项目和会话。详见[配对与权限](docs/server-guide.md#用现有网关配对)。

## 日常使用

输入框根据网关声明的能力显示候选。快捷短语和附件在加号菜单中，模型设置在输入框下方。

| 输入 | Codex | AGY 可写会话 |
| --- | --- | --- |
| `@关键词` | 搜索项目文件、目录、已安装应用和插件 | 补全项目路径 |
| `/` | 在已有会话中选择目标、审查或压缩 | 在行首补全技能名、动态工作流和自动化命令，选中后按文本发送 |
| `$` | 选择技能 | — |
| `!` | 进入服务端 Shell | — |

### AGY 续聊与额度

- **桌面续聊**　启动网关后执行 `~/.local/bin/tapmyagent agy-enable`，启用桌面扩展。需要原生 Hook 时，再执行 `~/.local/bin/tapmyagent agy-hooks-enable` 并重新加载 AGY。参阅[续聊、输入补全与官方远控入口](docs/continuation.md)。
- **账号额度**　使用操作权限配对后，点 Android 右上角的圆环即可切换模型组，查看周额度、5 小时额度、重置时间和本机 Token 历史估算。额度对应 Mac 上的 [AGY CLI](https://antigravity.google/docs/cli/commands/usage/) 登录账号。参阅[部署和账号说明](server/README.md#agy-额度)。

## 升级与迁移

用 `~/.local/bin/tapmyagent --version` 查看网关版本。建议同步更新网关和 Android，旧网关未声明的输入能力会隐藏。

- **更新现有网关**　安装新 PKG 或修改源码后，个人服务仍使用原程序。请按[服务端手册](docs/server-guide.md)升级，保留设备数据库和证书以沿用配对。从 Python 管理工具切换到 Rust 时，请按[迁移与回退指南](server-rs/INSTALL.md#从原-python-管理工具切换到-rust)保留设备和回执。
- **从改名前的 Android 应用迁移**　正式版包名为 `com.tapmyagent.android`，预览版为 `com.tapmyagent.android.preview`。新旧应用可同时安装，首次使用新应用需重新配对。旧应用的草稿和凭据不会自动迁移。覆盖安装需使用相同签名。

## 本机开发

### 从源码安装网关

网关与 Android 共用 [server/config.json](server/config.json)。开发机可在未纳入版本管理的 `server/config.local.json` 中只填写要覆盖的字段。首次从源码安装时，在仓库根目录运行 `./scripts/setup-server.sh`，详见[网关部署与验证](server-rs/README.md)。

网关运行文件和设备授权保存在 `~/Library/Application Support/TapMyAgent`。私钥、签名库、真实数据库和登录配置应保留在项目外。不要把项目目录作为公开站点发布。

### Android 构建

用 Android Studio 打开 `android/`，或在仓库根目录运行脚本。本机使用 JDK 21、Android SDK 37、Gradle 9.6.1。离线工具链默认位于 `~/Library/Developer/TapMyAgent`，包括 SDK、Gradle、依赖缓存和 `android-home` 下的预览版签名。若目录不存在，脚本可沿用原有的 `~/Library/Developer/MobileAgentProxy`。可用 `TAPMYAGENT_DEV_HOME` 显式指定工具链目录，用 `TAPMYAGENT_GRADLE` 指定 Gradle 可执行文件。缺少本机 Gradle 时会使用工程内的 Wrapper。

脚本默认离线构建。新开发机准备好 JDK 和 SDK 后，先运行以下命令获取依赖并构建预览版。

```sh
./scripts/android.sh :app:testDebugUnitTest :app:assemblePreview
```

只构建预览版可运行 `./scripts/android.sh --offline :app:assemblePreview`。输出位于 `android/app/build/outputs/apk/preview/app-preview.apk`，不会覆盖历史安装包。

### 测试与联调

在仓库根目录运行 `./scripts/test.sh` 执行双端单元测试，也可以按需选择以下命令。

```bash
python3 -B scripts/check-docs.py  # 仅检查本地文档链接和命令名
./scripts/android.sh            # 单元测试和预览 APK
./scripts/test.sh server        # Rust 后端测试
./scripts/test.sh integration   # 合成桌面会话，验证网关写入和回执
./scripts/test.sh desktop       # 真实桌面回归，含 Codex 临时只读会话
```

JVM 联调需要与 [CI 配置](.github/workflows/ci.yml) 中 `BUN_VERSION` 一致的 Bun，首次运行前在 `server/` 下执行 `bun install --frozen-lockfile`。旧版对照测试还需 Python 3.13。

联调使用回环 TLS、临时设备记录和本机已有的共享服务证书。测试类路径由当前 Android 工程导出，测试信任库从安卓预览版公钥证书临时生成。真实桌面回归还需要本机已有的隔离样本和 Codex 共享实例。如果没有已加载会话，测试会创建临时只读 Codex 会话，验证应用候选后取消订阅。两项联调均不会向真实模型提交消息。设置 `TAPMYAGENT_TEST_BACKEND=reference` 可用同一组命令验证旧网关。

### 持续集成与发布

[持续集成](.github/workflows/ci.yml) 分别检查 Android 与服务端，不使用真实桌面或设备凭据。`legacy/` 已从 Git 归档、安装和 CI 触发路径中排除。

推送 `vX.Y.Z` 或 `vX.Y.Z-rc.N` 标签后，[Actions](https://github.com/onetreegrove/tapmyagent/actions/workflows/ci.yml) 自动测试并发布 Android APK、Mac ARM64 与 Intel PKG。手动运行只演练。见[分发指南](docs/release.md)和[下载页](https://github.com/onetreegrove/tapmyagent/releases)。

## 目录

| 路径 | 内容 |
| --- | --- |
| [android/](android/README.md) | Android Studio 工程、Compose 界面、协议客户端和单元测试 |
| [server-rs/](server-rs/README.md) | 默认 Rust 网关、CLI、Sidecar、Hook 及测试 |
| [server/](server/README.md) | 共享默认配置、原 Bun / Node / Python 实现及对照测试 |
| [docs/](docs/) | 双端设计、协议及实测记录 |
| [scripts/](scripts/) | 构建和测试入口，按脚本位置定位项目 |
| [tests/integration/](tests/integration/) | JVM 客户端与网关的跨端联调 |
| `artifacts/android/` | 本机保留的改名前历史 APK，不纳入 Git |
| [legacy/](legacy/README.md) | 早期共享服务、CLI 实验与旧工具，仅供查阅 |

[架构与验收](docs/architecture.md) · [引擎接入协议](docs/engine-protocol.md) · [P0 实测](docs/p0-continuation.md) · [RC 1 历史说明](docs/rc-1.md) · [第三方许可](docs/third-party.md)

## 致谢

感谢 [hebo6](https://github.com/hebo6) 和所有贡献者开源 [Codex Android](https://github.com/hebo6/codex-android)。TapMyAgent 的 Android 客户端基于该项目开发，沿用了它的 Jetpack Compose 界面和 Codex app-server 通信实现，并在此基础上增加了 Mac 网关配对和 Antigravity 会话支持。

上游项目采用 [Apache License 2.0](android/LICENSE)。
