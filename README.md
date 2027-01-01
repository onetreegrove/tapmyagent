# TapMyAgent

在手机或另一台电脑上查看 Mac 上的 Codex 与 Antigravity（AGY）会话，向原会话发送文字并查看流式回复。连接中断后，客户端会回到原会话核对结果。无法确认时会提示你处理，不会自动重发。

当前为 Tauri 预览版，已在 Android 模拟器上验证真实会话。支持按项目浏览、跨引擎搜索公开对话、翻阅历史和复制代码。AGY 续聊需要 Mac 上的桌面扩展，仅支持普通项目的顶层会话。

从原生版迁移请先看[跨包切换与重新配对](client/README.md#从原生版切换到-tauri)。Android 正式包和 Mac 网关均支持[手动检查更新](client/README.md#手动检查更新)。

可以[配对多台 Mac](client/README.md#切换网关)，一次使用一台。Android 可按网关选择是否加密保存。使用操作码配对后，可以在手机上完成以下操作。

- 在 Codex 会话列表中[新建会话](client/README.md#新建-codex-会话)，选择 Mac 端项目目录并发送首条消息。
- 在侧栏[管理 Codex 会话](client/README.md#会话管理与项目分组)，可重命名、归档或恢复。
- 从完整会话或指定轮次[创建 Codex 会话分支](client/README.md#创建-codex-会话分支)，在新会话里继续尝试其他方案。
- 新建或续聊时[选择 Codex 权限模式](client/README.md#codex-权限模式)，核对服务器当前生效的沙箱和审批设置。
- 发送前用 `@` [引用项目路径](client/README.md#文件引用与会话变更)，为 Codex 或 AGY [选择模型](client/README.md#模型选择)。
- 使用[输入工具和执行详情](client/README.md#输入工具和执行详情)管理短语、选择技能、查看计划和后台命令。
- 在「管理」查看[账号、额度与扩展](client/README.md#账号额度与扩展)，可用操作取决于网关能力和 Mac 登录状态。
- 在[跨会话任务列表](client/README.md#跨会话任务列表)跟踪多个任务，处理 [Codex 审批与补充输入](client/README.md#codex-审批与补充输入)，或向[运行中的 AGY 追加指令或请求停止](client/README.md#agy-本轮控制)。
- 在[消息队列](client/README.md#codex-消息队列)里追加下一条 Codex 消息、撤回或移回输入框。
- 在 Android 的[管理网关](client/README.md#本机数据和后台提醒)里按配对开启加密草稿、离线阅读和任务提醒。
- 打开[会话变更](client/README.md#文件引用与会话变更)，按文件路径查看已完成的编辑。AGY 可显示的详情取决于网关版本与桌面记录。

[实施路线图](docs/roadmap.md) · [架构决策](docs/cross-platform.md) · [网关协议](docs/engine-protocol.md) · [Mac 与 Android 交付演练](docs/release.md)

## 启动客户端

准备 Bun、Rust stable 和 [Tauri 平台依赖](https://v2.tauri.app/start/prerequisites/)，在仓库根目录运行以下命令。

```sh
cd client
bun install --frozen-lockfile
bun run tauri dev
```

无需网关即可体验离线示例。仅预览界面可运行 `bun run dev`。连接真实网关请用 Tauri 应用。详见[客户端与联调说明](client/README.md)。

构建手机端请从 `client/` 运行 `bun run android:device` 或 `bun run ios:device`。没有 Apple 开发签名时，可用 `bun run ios:unsigned` 验证真机归档。详见[手机端构建](client/README.md#手机端构建)。

Android 正式签名候选包使用独立包名 `com.tapmyagent.client`，可与预览版并存，首次使用需重新配对。内测用户请先阅读[安装说明](docs/android-install.md)和[隐私说明](docs/privacy.md)。构建者可查看 [Android 签名与回退](client/README.md#android-签名与回退)及[内测包制作](client/README.md#android-内测交付)。

## 连接 Mac

已有运行中的 Rust 网关时，直接在 Mac 执行 `~/.local/bin/tapmyagent pair --read-only`，在客户端点「连接网关」。首次安装见[网关说明](gateway/README.md)。已安装 Python 版时可[迁移到 Rust 或回退](gateway/README.md#从-python-网关迁移和回退)，保留原有设备授权和回执。

只读码只能查看 AGY。续聊或访问 Codex 请用 `~/.local/bin/tapmyagent pair`。操作码允许[向 Codex 和 AGY 发送消息](client/README.md#原会话续聊)，任务沿用 Mac 上的会话权限。Android 可选加密保存配对和待核对的发送内容，其他情况下进程结束后需重新配对。请在 Mac 撤销不再使用的测试设备。

## 仓库结构

| 目录 | 职责 |
| --- | --- |
| [client/](client/) | Vue 3 + TypeScript 界面，Tauri 2 宿主与 Rust 通信模块，隔离联调入口 |
| [gateway/](gateway/) | 独立的 Rust 网关，负责设备授权、引擎接入、桌面操作与回执 |
| [docs/](docs/) | 架构、协议和阶段验收标准 |

本分支独立构建。原 Kotlin Android 客户端、参考服务和历史发布资料保留在 [main](https://github.com/onetreegrove/tapmyagent/tree/main)。仓库没有为全部代码指定统一开源许可证。

## 清理本地构建缓存

在仓库根目录运行 `python3 scripts/clean.py` 预览。停止正在进行的构建后，运行 `python3 scripts/clean.py --apply` 执行。默认清理发布构建、增量缓存和部分跨平台构建产物，保留宿主与 Android 调试依赖。

磁盘紧张时可用 `python3 scripts/clean.py --deep` 预览，再用 `python3 scripts/clean.py --deep --apply` 额外清理 Rust 调试依赖和 Android 构建中间文件。下次编译需要重建依赖，耗时会增加。两种模式都只处理脚本列出的 Git 忽略路径，保留移动端交付包和签名密钥。预览依据文件分配块估算，硬链接和共享数据会影响实际释放量。

两个 Rust 工程默认关闭开发和测试构建的增量缓存与调试信息。仍会复用编译过的依赖。需要源码调试时可临时设置 `CARGO_PROFILE_DEV_DEBUG=2`，需要增量编译时设置 `CARGO_INCREMENTAL=1`。
