# 原生 Mac 网关安装与回退

Rust 是默认服务端。运行仓库内测试不会安装服务。现有网关的用户先按 [对照测试](README.md) 验证，避免两个实例同时访问实际的设备库、续聊回执或桌面套接字。

## 编译和首次部署

使用已登录 macOS 桌面的普通用户，不用 sudo。生产二进制包含网关、CLI、Hook 和 Sidecar。编译需要 Rust 工具链和 Xcode 命令行工具。运行时无需 Bun、Node 或 Python。使用 Codex 需已有共享实例。AGY 的读写仍受已验证桌面版本限制，续聊需要桌面提供的 agentapi。

1. 在 [默认配置](../server/config.json) 的基础上准备本机覆盖文件 `server/config.local.json`。支持 `host`、`port`、`shared`、`tlsDirectory`、`engines`、`desktopHome` 和 `desktopPlist`。路径必须为绝对路径或以 `~/` 开头。覆盖文件不能更改已验证的 AGY 版本。`engines` 省略时自动检测，空数组关闭所有引擎。
2. 确认 `tlsDirectory`（默认与 `shared` 相同）里的 `tls.pem`、`tls.key` 是当前用户私有文件。公钥证书须与 [Android 预览证书](../android/app/src/preview/res/raw/codex_share.pem) 一致并适用于配置的主机名或 IP。换用私有证书时先更新预览证书，再构建匹配的预览客户端和 Rust 二进制。私钥只留在 Mac。
3. 在仓库根目录执行以下命令。没有覆盖文件时省略 setup 后的路径参数。

```sh
cargo build --manifest-path server-rs/Cargo.toml --release --locked
server-rs/target/release/tapmyagent setup server/config.local.json
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent engines
```

setup 在 `~/Library/Application Support/TapMyAgent/server/` 放置程序、本机覆盖文件和证书副本，并创建 `~/.local/bin/tapmyagent` 符号链接。匹配的默认配置已编译进程序。已有同名程序、目录或登录项时会拒绝安装。此步骤不启动进程，不注册扩展。后续仅修改已安装目录内的 `config.local.json`，执行 restart 生效。

## 运行与配对

以下用 `tapmyagent` 代替完整命令路径。先用 `tapmyagent start` 启动；需要登录自启时用 `tapmyagent install`。通过 `tapmyagent status` 检查证书和匿名拒绝。运行 `tapmyagent pair --read-only` 生成只读配对码，或用 `tapmyagent pair` 授予操作权限。配对码五分钟有效，只能使用一次。授权管理及 AGY 开关沿用 [原有命令](../docs/server-guide.md#命令速查)。

- `tapmyagent agy-enable` 配置原生 Sidecar。确认 AGY 连接后，可运行 `tapmyagent agy-hooks-enable` 并重新加载桌面端。处理同名配置冲突时先检查原始配置，CLI 不覆盖第三方条目。
- `tapmyagent stop` 保留设备授权及自启设置，并使所有未使用的配对码作废。
- `tapmyagent uninstall` 停服、移除本项目的登录项和扩展、清除全部设备授权，但保留程序文件。切换版本时不要执行。
- `tapmyagent agy-stats` 按状态输出回执数量、带时间记录数、最早与最晚创建时间和逻辑字节数。旧记录可能没有时间。保留取消记录以阻止迟到请求，勿按年龄删除。
- `tapmyagent agy-pending` 列出需要核对的消息。仅在服务停止、确认真实桌面状态后，用 `tapmyagent agy-resolve 设备ID 消息ID confirmed` 或 `cancelled` 人工标记。命令不会重发消息。

## 从原 Python 管理工具切换到 Rust

仅在新旧回归、设备库副本验证和目标 Mac 验收均通过后使用。迁移不会自动开始。不要执行 uninstall，避免清除设备。操作前核对所有在途任务，先让它们结束，或在 Mac 确认桌面状态。若启用了 AGY 续聊或 Hook，先退出 AGY，保留原扩展配置。随后用原 CLI 停服并备份状态目录、AGY 配置及登录项。

可在停服前运行 `server-rs/target/release/tapmyagent migrate --check`，只读预检证书、登录项及扩展归属。在仓库根目录用编译好的程序显式切换。

```sh
~/.local/bin/tapmyagent agy-pending
~/.local/bin/tapmyagent stop
# 此时保存上述备份
server-rs/target/release/tapmyagent migrate
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
```

命令沿用现有 `server/` 目录和链接。它保存原 Python 入口、登录项和扩展条目到私有文件 `server/.legacy-install.json`，转换已识别的登录项、Sidecar 和 Hook，不移动或重建 SQLite，不修改证书、原源码和本机配置。迁移后默认配置仍从原安装的 `server/config.json` 加载，AGY 兼容版本始终以编译时设置为准。出现同名条目冲突时请先核对现有内容。启用过扩展时重新打开 AGY 检查连接。如果从未启用过 AGY 且还没有回执表，直接用原授权设备核对消息即可。

如需恢复旧版，请保持原 Bun、Node 和 Python 安装可用，先恢复到迁移前的扩展开关组合，退出 AGY，再执行以下命令。它会恢复原 Python 程序、登录项和扩展条目，并保留其他 Hook 的修改。切换期间不要修改配置或手动启动服务。

```sh
~/.local/bin/tapmyagent stop
~/.local/bin/tapmyagent rust-backout
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
```

切换涉及多个文件。各文件逐个原子替换，普通写入失败时按相反顺序撤回已完成的步骤。系统崩溃、断电或并发编辑导致回退失败时，先保留所有备份并核对状态，不要在部分切换的情况下启动服务。两种程序均不得重发未知状态的消息。

## Rust 版本间升级与回退

使用可信来源的本机可执行文件，升级前核对发布方提供的签名或校验值。候选程序会以当前用户身份执行 `--version`，此自检只验证程序可运行。先检查在途回执，停服后备份整个状态目录。核对候选版本支持原有数据库，并保留备份直到升级回归通过。

```sh
tapmyagent agy-pending
tapmyagent stop
tapmyagent upgrade /absolute/path/to/tapmyagent
tapmyagent doctor
tapmyagent start
tapmyagent status
```

更新只替换程序，保留上一版为 `tapmyagent.previous`，不变更设备、回执、配置或证书。回退时停服执行 `tapmyagent rollback`，之后重新执行 doctor 和 start。若启用了 AGY 扩展，重新加载 AGY，使现有 Sidecar 使用切换后的程序。回退程序不会还原数据库文件。

## 安装与管理测试

```sh
cargo test --manifest-path server-rs/Cargo.toml --locked cli::
```

测试使用临时目录和测试程序，验证设置冲突、设备库保留、升级回退、回执事务、登录项结构、Hook 与 Sidecar 增删。TLS 探测测试用系统 OpenSSL 生成临时证书，在回环地址启动禁用所有引擎的实际 Rust 网关。测试不调用 launchctl 注册或卸载真实服务。登录、重新启动、SSH 断开、桌面重新加载和手机 VPN 配对应在独立 Mac 环境中另行验收。
