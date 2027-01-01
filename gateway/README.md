# Mac 网关

网关以已登录桌面的普通用户运行。Codex 依赖同一用户的共享实例，AGY 依赖受支持版本的桌面数据。配置见 [defaults.json](defaults.json)。客户端与网关各自构建，可用已有 Rust 网关直接验证客户端。

使用 PKG 时先看[安装与升级](../docs/mac-install.md)。构建和检查两种架构的安装包见[交付演练](../docs/release.md)。

## 首次安装

仅在尚未安装的 Mac 上执行。以下命令从本目录运行。准备一个手机或另一台电脑可访问、Mac 可绑定的地址，在本目录创建未纳入版本管理的 `config.local.json`。用自己的地址替换示例域名。

```json
{
  "host": "mac.example.org",
  "port": 8393,
  "tlsDirectory": "~/Library/Application Support/TapMyAgentTLS"
}
```

若专用证书目录尚不存在，setup 会生成自签名证书。已有目录需提供当前用户所有、权限为 600 的 tls.pem 和 tls.key，证书需匹配 host。请勿提交私钥、设备数据库或配对码。

```sh
cargo build --release --locked
./target/release/tapmyagent setup config.local.json
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
```

安装和设备记录位于 `~/Library/Application Support/TapMyAgent`。使用 `install` 开启登录自启，`stop` 暂停服务。请勿为切换代码分支执行 uninstall，该命令会撤销配对。

## 从 Python 网关迁移和回退

适用于 `main` 的 Python 管理命令和 Bun 网关，原安装目录为 `~/Library/Application Support/TapMyAgent/server`。用安装时的 Mac 桌面用户操作，保留原 Python、Bun、Node、源文件及依赖。请勿运行 `setup` 或 `uninstall`。

**预检**　在本目录构建候选程序。旧服务运行时也可检查。预检核对安装归属、证书与私钥、主机名、有效期、设备库和 AGY 回执。服务已加载时还会验证 TLS 和匿名拒绝。预检不会切换程序或启停服务。

```sh
cargo build --release --locked
./target/release/tapmyagent migrate --check
```

**切换**　等待任务空闲，停止从客户端发起请求。启用过 AGY 续聊或 Hook 时先退出 AGY，等待通道断开。执行 `~/.local/bin/tapmyagent stop`，确认服务已停，备份安装目录、状态目录和证书目录。停止服务会作废未使用的配对码。每步成功后再执行下一步。

```sh
./target/release/tapmyagent migrate
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
~/.local/bin/tapmyagent devices
~/.local/bin/tapmyagent agy-pending
```

确认服务正常后再打开 AGY。命令和原有登录项、Sidecar、Hook 会切换到 Rust，原入口与受管配置备份在 `server/.legacy-install.json`。切换保留原配置、证书和 `devices.sqlite`。已配对客户端可继续使用原授权。若换用另一客户端包，仍需[单独配对](../client/README.md#从原生版切换到-tauri)。待核对消息应对照桌面确认，避免重复发送。

**回退**　如更改过 AGY 扩展或 Hook 的启用状态，请先恢复迁移时的设置，退出 AGY，再停服务。用已安装的命令执行以下步骤。

```sh
~/.local/bin/tapmyagent stop
~/.local/bin/tapmyagent rust-backout
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
```

回退恢复 Python 命令和原登录项，保留当前授权、撤销和回执。成功后移除迁移备份。遇到同名项冲突、备份异常或切换中断时，保持服务停止，核对配置与备份后再启动。请勿直接覆盖设备库，否则可能恢复已撤销的授权。

## 配对和权限

| 运行 ~/.local/bin/tapmyagent 时的参数 | 用途 |
| --- | --- |
| `pair --read-only` | 只读 AGY，无法访问 Codex |
| `pair` | 操作设备，允许访问授权的 Codex 和 AGY 功能 |
| `devices`、`revoke ID` | 列出设备或撤销指定授权 |
| `engines` | 查看引擎状态与能力 |
| `--help` | 查看管理、AGY 扩展和回执命令 |

配对码五分钟内有效一次，新码会使旧码失效。使用自签名证书时，从可信 Mac 向客户端提供安装目录下 server/mac-public.pem 的公开证书。详见[客户端说明](../client/README.md)。

## 连接诊断

本分支的网关为 TLS 握手和 WebSocket 升级合计预留 12 秒，已连接会话的单次写入超时仍为 5 秒。同时最多处理 32 个握手和 24 条已认证连接。

用 `~/.local/bin/tapmyagent logs` 查看时间和分类。`TlsTimeout` 或 `UpgradeTimeout` 表示对应阶段超时，`Authorization` 表示鉴权未通过，`Capacity` 表示连接数达到上限。同一类别每分钟最多输出一次，计数从进程启动时累积。状态检查本身会触发匿名拒绝。诊断不记录地址、配对码、令牌和会话内容。

## 手动检查网关更新

已安装本分支且包含更新命令时，在 Mac 本机执行。请使用安装网关的桌面用户。

```sh
~/.local/bin/tapmyagent check-update
~/.local/bin/tapmyagent update
```

第一条检查 [本分支发布通道](../updates/README.md) 并验证清单签名，显示新版本和说明。第二条重新检查并安装当时最新的适用版本。请先备份，确认网关正在运行、桌面任务空闲且没有待确认的 AGY 消息。命令按架构下载 PKG，先检查摘要，再展开并核对程序版本。通过后使用本地升级脚本短暂重启服务，保留上一版。失败时用 `status` 和 `doctor` 核对服务。手机只展示命令，不能远程发起网关替换。

## 维护与测试

代码变更不会替换已安装服务。尚无适用在线发布或旧安装缺少更新命令时，可本地升级。已有 Rust 安装可在确认空闲、有备份且信任候选二进制后，先构建 release，再运行 `bash upgrade-local.sh`。该脚本会重启服务。手动回退时先 stop，执行 rollback 后 start 并用 doctor 检查。

运行 `cargo test --locked` 验证设备注册、TLS、桌面数据、回执和本地服务管理。跨端联调请看[隔离测试](../client/README.md#验证)。联调不需要启动已安装的服务。

在包含基线提交 `9f48ad5` 的本地仓库中，可从本目录运行 `python3.13 tests/legacy_migration.py` 复验迁移。需要 Bun、已缓存的 Cargo 依赖及本机回环端口。测试使用临时 HOME、模拟的 launchctl 和旧版程序生成的测试数据。
