# Mac 网关

网关以已登录桌面的普通用户运行。Codex 依赖同一用户的共享实例，AGY 依赖受支持版本的桌面数据。配置见 [defaults.json](defaults.json)。客户端与网关各自构建，可用已有 Rust 网关直接验证客户端。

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

## 维护与测试

代码变更不会替换已安装服务。当前分支只提供本地升级与回退，不跟随其他分支的发布通道。已有 Rust 安装可在确认空闲、有备份且信任候选二进制后，先构建 release，再运行 `bash upgrade-local.sh`。该脚本会重启服务。手动回退时先 stop，执行 rollback 后 start 并用 doctor 检查。旧 Python 安装的迁移工具保留在 main。

运行 `cargo test --locked` 验证设备注册、TLS、桌面数据、回执和本地服务管理。跨端联调请看[隔离测试](../client/README.md#验证)。联调不需要启动已安装的服务。
