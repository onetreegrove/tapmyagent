> **旧版对照实现**　默认网关已迁移至 [Rust](../server-rs/README.md)。新装、原地迁移和回退请看[原生安装说明](../server-rs/INSTALL.md)。下文保留旧版部署及协议资料。

# TapMyAgent · Mac 网关

[服务端命令与配置手册](../docs/server-guide.md) · [引擎接入协议](../docs/engine-protocol.md) · [架构方案与验收清单](../docs/architecture.md) · [飞书评审稿](https://paoyoudocs.feishu.cn/docx/SqO0dCHbFoG61hxhXxecnx90nYf)

此版本适配本机 macOS、Antigravity 桌面 2.43.1 和已运行的 Codex 共享实例。服务端在本机运行，手机通过 VPN 连接。首次安装只放置文件，启动和登录自启由本人控制。

## AGY 额度

test.27 的网关通过官方 [`agy usage --json`](https://antigravity.google/docs/cli/commands/usage/) 查询模型组额度。Mac 上先以运行网关的用户执行该命令，确认账号和模型组正确。本机验证版本为 AGY CLI 1.6.4。网关依次检查 `~/.local/bin/agy`、`/opt/homebrew/bin/agy`、`/usr/local/bin/agy`。无需额外启用 Hook，已配对的操作设备可用。只读设备没有此权限。

若额度与桌面不符，先在 Mac 上用 `agy login --status` 对照桌面登录账号。官方用量结果没有可比对的桌面账号标识。面板显示 CLI 登录账号的额度，未返回百分比的窗口会省略，缺少重置时间的窗口会标注。Token 图表按 Mac 当地日期统计最近 30 天可识别的 AGY 桌面生成记录，含输入、输出及缓存，不区分账号和模型组。它是本机估算，不能用于推算官方配额或账单。切换账号后手动刷新。

## 从源码首次安装

准备 Python 3.13 和 Bun。启用 Codex 时还需要 Node 和已有的共享实例。网关默认复用共享目录的 TLS 文件，也可以用 `tlsDirectory` 单独指定。用运行桌面应用的普通用户在项目根目录执行。安装程序会校对 Android 预览版公钥证书与共享服务的 `tls.pem`，安装锁定的依赖并创建管理命令。私钥仍留在共享服务目录。安装过程不会启动服务、注册扩展或覆盖已有安装。

```sh
python3.13 -I scripts/setup-reference-server.py
~/.local/bin/tapmyagent doctor
```

程序位于 `~/Library/Application Support/TapMyAgent/server/`，设备数据库和状态文件位于上一级。安装前可在 `server/config.local.json` 覆盖 `host`、`port`、`bun`、`node`、`shared`、`desktopPlist`、`desktopHome`。路径使用绝对路径或以 `~/` 开头。安装时会复制此配置。桌面兼容版本只在项目的 `config.json` 中维护，本地配置无法跳过版本检查。

换用另一台 Mac 时，把 Android 工程中的 `android/app/src/preview/res/raw/codex_share.pem` 换成对应的公开证书。构建预览版会按配置生成仅针对目标主机的信任规则。安装脚本只放置服务端文件，手机安装包请单独构建。已有安装仍使用原有代码及配置。

## 从旧网关切换

两套网关默认使用同一端口 `8393`。切换前先核对旧网关的待处理消息，停用旧桌面扩展并停止旧网关，确认旧登录项不会在下次登录时占用端口。若需保留旧设备授权，请勿卸载旧网关。

用 `~/.local/bin/tapmyagent` 管理 TapMyAgent 网关。它使用独立的设备数据库、登录项 `com.tapmyagent.server` 和桌面扩展 `tapmyagent-continuation`。设备授权和续聊回执不会自动迁移，切换后需重新配对。详见[切换与回退](../docs/server-guide.md#切换与回退)。

## 手机连接

在仓库根目录运行 `./scripts/android.sh --offline :app:assemblePreview`，把 `android/app/build/outputs/apk/preview/app-preview.apk` 安装到手机。应用显示为「TapMyAgent 测试」。它有独立的应用 ID，需要首次配对。以下操作用已登录 Mac 桌面的普通用户通过 SSH 完成，无需 sudo。

先检查依赖并启动网关。若希望登录 Mac 时自动启动，将下面的 `~/.local/bin/tapmyagent start` 换成 `~/.local/bin/tapmyagent install`。服务通过 launchd 运行，断开 SSH 后仍然有效。

```sh
~/.local/bin/tapmyagent doctor
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
```

需要 AGY 续聊时，先打开并登录 Mac 上的 Antigravity 2.43.1，再运行 `~/.local/bin/tapmyagent agy-enable` 注册桌面扩展。扩展可能产生一个专属项目，所有 `operator` 设备都能在普通项目中续聊。若仅查看，跳过此步。

已与该网关配对的手机可跳过配对。新设备按需选择一条命令，在自己的私密终端生成 32 位一次性配对码。新码覆盖前一个未使用的码，5 分钟有效。请勿转发或录屏。

- `~/.local/bin/tapmyagent pair` 授予现有 Codex 实例的完整控制权，启用扩展后还可续聊 AGY。
- `~/.local/bin/tapmyagent pair --read-only` 仅允许查看 AGY，不能访问 Codex。

打开侧边栏 → 添加服务器，填写名称、WSS 根地址和一次性配对码，点「配对并连接」。服务器下按权限显示当前引擎。用 `tapmyagent engines` 对照本机探测结果。test.16 需要两端同时更新，并确认引擎具备 `activity.search`。保留 test.10 及以后网关的设备数据库和证书时，无需重新配对。

所有引擎共用「聊天记录」和「按项目」两个视图。可按手机本地日期或按项目分组，两种视图都支持完整计数、组内独立分页、记忆开合状态以及全部展开和收起。支持搜索项目名、目录和会话标题。

选择 AGY 后可浏览桌面项目、目录、会话。打开未归档的普通项目原会话，等待桌面空闲、历史同步且最后一步为已完成的可见回复，输入纯文本并点「发送」。每条最多 8192 个 UTF-8 字节，可选择模型，沿用桌面工具权限。发送可能产生模型用量，并可能在 Mac 上执行工具。回执会自动查询。升级网关后重新加载 AGY 续聊扩展，客户端收到模型能力后才允许选择。桌面端退出时本地历史可能仍然可用。依赖私有存储结构，升级到未验证版本会停止读取，不能保证所有内容都已索引。

## test.23-hotfix.1 本轮控制

兼容 test.23 手机端。实测修正 AGY 2.43.1 的 Hook 日志路径，并支持收到本轮停止回执后继续原会话。升级网关后需重载桌面续聊扩展。

启用桌面续聊后，运行 `tapmyagent agy-hooks-enable`，再重新加载 AGY。该选项在 AGY 全局 hooks.json 中合并原生回调。使用 `tapmyagent agy-hooks-disable` 可单独移除。本轮补充或停止只在当前会话收到可用回调后出现。详见[安装、限制及验收](../docs/continuation.md)。

## 管理与回退

- `tapmyagent agy-disable` 停止接收续聊并移除本扩展。不会取消已提交的桌面任务。`tapmyagent stop` 仅停止网关，不会取消扩展注册。卸载时一并移除扩展。
- `tapmyagent agy-stats` 按状态输出回执数量、带时间记录数、最早与最晚创建时间和逻辑字节数。旧记录可能没有时间。保留取消记录以阻止迟到请求，勿按年龄删除。
- `tapmyagent agy-pending` 列出尚未核实的设备 ID、消息 ID、完整会话 ID和状态。优先在手机点「核对」。若索引缺失等原因导致长期无法核对，在 Mac 检查完整历史和任务状态，确认无在途提交后停止网关。用 `tapmyagent agy-resolve 设备ID 消息ID confirmed` 标记已送达，或仅在确定未送达时使用 `cancelled`。重新启动后手机点「核对」。这两条命令都不发送消息。


- `tapmyagent status` 核对进程、TLS 和匿名访问拒绝。用 `tapmyagent doctor` 检查环境与引擎。找不到命令时用完整路径 `~/.local/bin/tapmyagent`。
- `tapmyagent install` 启动并启用登录自启。 `tapmyagent stop` 停止并作废未兑换的配对码，保留已有配对与自启配置。 `tapmyagent restart` 重启网关。
- `tapmyagent devices` 列出设备编号、权限和配对时间。 `tapmyagent revoke 设备编号` 撤销指定凭证，强制关闭其所有引擎连接。仅删除手机内的入口不会撤销设备凭证。重新配对前删除该设备对应的旧入口。
- `tapmyagent logs` 查看网关最近的错误。 `tapmyagent uninstall` 停服、取消登录自启、清除全部设备授权，保留程序和 APK。回退需要配套的旧客户端和网关。不会关闭或替换 Codex、AGY 应用。

## 技术边界

Bun 处理 TLS、一次性兑换、授权与路由。手机储存加密的设备凭证，Mac 的用户私有 SQLite 仅保存随机凭证摘要。Mac 本机管理员通过 SSH 管理。TLS 使用本机现有的共享证书和密钥。Codex 路径通过独立 Node 进程连接已检查属主与权限的 Unix 套接字，不读取 8391 的访问令牌，不开第二个 Codex 实例。

AGY 的同步、索引查询和续聊回执在独立 Worker 中处理。单条订阅读取异常会暂停该会话写入，索引恢复后重新同步。AGY 以桌面项目 ID 和原会话 ID 关联数据，过滤 CLI，子会话可从父会话只读打开。适配器仅执行只读查询，区分实时 WAL 和静态快照。客户端按当前会话变更刷新快照，未实现持久事件游标或离线系统推送。实时文字只接受已验证的公开回复字段，无法识别时等待桌面完成索引。短暂输出可能合并。只展示可还原的文本，部分历史、工具、附件和审批未呈现。普通项目续聊通过桌面自带的 agentapi 提交，网关只保存消息摘要和回执元数据。指定项目新建、原生审批和附件发送可通过官方远控处理。本轮停止需启用 Hook。详见[续聊协议与限制](../docs/continuation.md)。

## 验证

以下命令从项目根目录运行。联调驱动位于 [tests/integration](../tests/integration/)，使用当前项目的安卓类路径。模拟续聊只写临时数据，桌面回读需要现有 Codex 和 AGY 隔离样本。两项均不向真实会话发送消息。

```sh
TAPMYAGENT_TEST_BACKEND=reference ./scripts/test.sh server
TAPMYAGENT_TEST_BACKEND=reference ./scripts/test.sh integration
TAPMYAGENT_TEST_BACKEND=reference ./scripts/test.sh desktop
```

[P0 普通项目续聊记录](../docs/p0-continuation.md)包含两条原会话的实测结果与限制。验证工具不包含在后台服务中。离线测试使用合成数据，不接触真实会话。

```sh
python3.13 -B -m unittest discover -s server/tests -v
```

对本人指定的两条会话，可将完整 ID 保存在本地变量 `ID_A` 和 `ID_B` 中。以下两条命令只读复核，要求最后一轮仍为校验消息，JVM 联调还需要上述构建环境。

```sh
python3.13 -I -B server/tools/verify-desktop.py "$ID_A" "$ID_B" --read-back
TAPMYAGENT_TEST_BACKEND=reference P0_THREAD_IDS="$ID_A,$ID_B" ./scripts/test.sh desktop
```

省略验证工具的模式参数可预检两条新样本。只有在单独授权的桌面 Sidecar 中显式传入 `--send-once` 才会实际发送，按顺序每条最多一轮。会产生用量，且历史前五个字符会出现在回复中，需提前确认内容适合测试。执行标记用于阻止重发。结果不明时仅只读核对，不删除标记重试。
