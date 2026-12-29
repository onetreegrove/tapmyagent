# TapMyAgent 原生 Mac 网关

默认后端使用 Rust。网关、CLI、AGY Sidecar 和 Hook 由同一可执行文件提供。
[安装、迁移与回退](INSTALL.md) · [Android 引擎协议](../docs/engine-protocol.md) · [命令手册](../docs/server-guide.md)

## 运行结构

| 模块 | 职责 |
|---|---|
| [gateway](src/gateway.rs) 与 [registry](src/registry.rs) | TLS、WebSocket、一次性配对、设备角色和撤销 |
| [engines](src/engines.rs) 与 [activity](src/activity.rs) | 引擎发现、目录订阅、连接内快照、分页与正文检索 |
| [codex](src/codex.rs) | 直接连接现有共享实例的私有 Unix Socket |
| [desktop](src/desktop.rs) | 检查 AGY 版本，读取公开历史、详情、文件、输入候选和用量 |
| [agy](src/agy.rs) 与 [hook](src/hook.rs) | 续聊、持久化回执、本轮控制、AGY 原生扩展及 Hook |
| [cli](src/cli.rs) | 安装、launchd、诊断、设备管理与版本切换 |

网关保持 `gateway-v1` 与 `agent-v1`。部署仍需 Mac 上已有的引擎、证书及相应授权。AGY 写入通过桌面提供的 agentapi，额度查询使用可选的 agy CLI。服务运行无需安装 Bun、Node 或 Python。原版代码保留在 [server](../server/README.md)，仅作对照和回退。

## 验证

从仓库根目录执行。编译使用支持 Rust 2024 的稳定版工具链，测试环境为 Rust 1.95。独立测试需要 OpenSSL、SQLite 构建工具和本地套接字权限。JVM 测试由 Bun 启动，沿用原有 JDK、SDK、预览证书和测试样本。

```sh
./scripts/test.sh server
./scripts/test.sh integration
./scripts/test.sh desktop
TAPMYAGENT_TEST_BACKEND=reference ./scripts/test.sh server
TAPMYAGENT_TEST_BACKEND=reference ./scripts/test.sh integration
TAPMYAGENT_TEST_BACKEND=reference ./scripts/test.sh desktop
```

integration 使用临时设备库和合成桌面，覆盖角色隔离、第三引擎、搜索、原生回执、断线重连、过期草稿和本轮控制。desktop 读取真实桌面公开历史，区分未加载和已加载的 Codex 会话。如果没有可用的已加载会话，使用只读临时会话验证应用候选，随后取消订阅。不会发送模型消息。两套 JVM 联调共用编译目录，应依次执行。

```sh
cd server-rs
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo build --locked
bun --no-env-file test compat.test.ts
cargo test --locked -- --include-ignored
cargo build --release --locked
```

最后一组测试包含手动启用的本机桌面差异检查，只在已配置真实 AGY 样本的开发机运行。`harness.ts` 只负责启动和清理测试环境。`--isolated` 仅调试构建可用，绑定回环随机端口，不接管已安装服务的设备库或扩展。
