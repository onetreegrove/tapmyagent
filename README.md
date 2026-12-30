# TapMyAgent

通过手机或另一台电脑，查看 Mac 上的 Codex 与 Antigravity（AGY）编程会话。目标是在离开工位后继续原会话，并能确认操作是否生效。

当前为 **Tauri 只读预览版**。可体验离线示例，也可以配对现有 Mac 网关，切换引擎、搜索已加载的会话、读取历史文本。发送、审批、实时订阅与凭据持久化尚未开放。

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

只读码只能查看 AGY。访问 Codex 需要操作授权，即使预览版仅提供查询，操作令牌仍具有写权限。退出应用后需重新配对。请撤销不再使用的测试设备。

## 仓库结构

| 目录 | 职责 |
| --- | --- |
| [client/](client/) | Vue 3 + TypeScript 界面，Tauri 2 宿主与 Rust 通信模块，隔离联调入口 |
| [gateway/](gateway/) | 独立的 Rust 网关，负责设备授权、引擎接入、桌面操作与回执 |
| [docs/](docs/) | 架构、协议和阶段验收标准 |

本分支独立构建。原 Kotlin Android 客户端、参考服务和历史发布资料保留在 [main](https://github.com/onetreegrove/tapmyagent/tree/main)。仓库没有为全部代码指定统一开源许可证。
