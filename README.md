# TapMyAgent

通过手机或另一台电脑，查看 Mac 上的 Codex 与 Antigravity（AGY）编程会话。目标是在离开工位后继续原会话，并能确认操作是否生效。

当前为 **Tauri 只读预览版**。可体验离线示例，也可以配对现有 Mac 网关，切换引擎、搜索已加载的会话、分页读取历史文本和复制代码。临时断线时可继续阅读已加载的内容，应用会有限次重试。Android 支持加密保存配对，已在模拟器上验证 Codex 和 AGY 真实会话。发送、审批和实时订阅尚未开放。

[实施路线图](docs/roadmap.md) · [架构决策](docs/cross-platform.md) · [网关协议](docs/engine-protocol.md)

## 启动客户端

准备 Bun、Rust stable 和 [Tauri 平台依赖](https://v2.tauri.app/start/prerequisites/)，在仓库根目录运行以下命令。

```sh
cd client
bun install --frozen-lockfile
bun run tauri dev
```

无需网关即可体验离线示例。仅预览界面可运行 `bun run dev`。连接真实网关请用 Tauri 应用。详见[客户端与联调说明](client/README.md)。

构建手机端请从 `client/` 运行 `bun run android:device` 或 `bun run ios:device`。没有 Apple 开发签名时，可用 `bun run ios:unsigned` 验证真机归档。详见[手机端构建](client/README.md#手机端构建)。

## 连接 Mac

已有运行中的 Rust 网关时，直接在 Mac 执行 `~/.local/bin/tapmyagent pair --read-only`，在客户端点「连接网关」。首次安装见[网关说明](gateway/README.md)。

只读码只能查看 AGY。同时查看 Codex 和 AGY 请用 `~/.local/bin/tapmyagent pair`。此授权具有写权限，预览客户端仅提供查询。Android 可勾选加密保存配对，其他情况下应用进程结束后需重新配对。请在 Mac 撤销不再使用的测试设备。

## 仓库结构

| 目录 | 职责 |
| --- | --- |
| [client/](client/) | Vue 3 + TypeScript 界面，Tauri 2 宿主与 Rust 通信模块，隔离联调入口 |
| [gateway/](gateway/) | 独立的 Rust 网关，负责设备授权、引擎接入、桌面操作与回执 |
| [docs/](docs/) | 架构、协议和阶段验收标准 |

本分支独立构建。原 Kotlin Android 客户端、参考服务和历史发布资料保留在 [main](https://github.com/onetreegrove/tapmyagent/tree/main)。仓库没有为全部代码指定统一开源许可证。

## 清理本地构建缓存

在仓库根目录运行 `python3 scripts/clean.py` 预览。停止正在进行的构建后，运行 `python3 scripts/clean.py --apply` 执行。仅处理脚本列出的 Git 忽略路径，保留 Android 当前目标、宿主调试依赖、移动端交付包和证书密钥。预览依据文件分配块估算，硬链接和共享数据会影响实际释放量。

两个 Rust 工程默认关闭开发和测试构建的增量缓存与调试信息。仍会复用编译过的依赖。需要源码调试时可临时设置 `CARGO_PROFILE_DEV_DEBUG=2`，需要增量编译时设置 `CARGO_INCREMENTAL=1`。
