# TapMyAgent 服务端命令与配置手册

适用版本为 Android `0.1.6-test.16` 与支持 [gateway-v1 和 activity/list](engine-protocol.md) 的 macOS 网关。**从 test.9 升级需同步更新网关并重新配对，旧版入口和草稿不迁移。** 请用已登录 Mac 桌面的同一普通用户打开终端或 SSH，所有命令都在 Mac 上执行，无需 `sudo`。

[手机配对](#用现有网关配对) · [常用命令](#命令速查) · [配置](#配置文件和参数) · [首次安装](#首次安装新版网关) · [切换与回退](#切换与回退) · [回执](#核对续聊回执) · [排障](#常见问题)

## 用现有网关配对

在 Mac 上用 `~/.local/bin/tapmyagent` 管理网关。尚未安装时，请先按[首次安装](#首次安装新版网关)准备服务端。从旧网关迁移时，先看[切换与回退](#切换与回退)。

### 1. 确认网关状态

```sh
~/.local/bin/tapmyagent status
```

若提示「网关已停止」，执行下面的启动命令。若已显示「网关已运行」，直接进行配对。断开 SSH 不会停止已启动的网关。

```sh
~/.local/bin/tapmyagent start
```

### 2. 选择手机权限

**只选一种配对方式。** 每次生成新码都会作废之前未使用的码。配对码为 32 位小写十六进制字符，5 分钟内可用一次。请勿转发、截图或写进配置文件。

| 需求 | 生成配对码的命令 | 授权范围 |
| --- | --- | --- |
| 自己的手机 | `~/.local/bin/tapmyagent pair` | `operator` 可完整操作 Codex，启用扩展后还能续聊 AGY |
| 只查看 Antigravity | `~/.local/bin/tapmyagent pair --read-only` | `viewer` 只能查看 AGY，不能发消息或访问 Codex |

### 3. 在手机上连接

1. 手机接入能访问 Mac 的 VPN 或内网，打开「TapMyAgent 测试」。
2. 进入 **侧边栏 → 添加服务器**，填写主机名称。
3. 核对地址。当前预览版默认是 `wss://10.130.0.141:8393`。只填根地址，保留端口，不加路径或查询参数。
4. 粘贴终端最后一行的配对码，点 **配对并连接**。侧边栏在这台主机下显示已授权的引擎，可手动刷新目录。测试连接不消耗配对码。

新应用与原「Codex 测试」可共存，首次使用需独立配对。同一台手机已有可用入口时，日常启动网关无需重新配对。

### 4. 可选开启 AGY 续聊

在 Mac 上打开并登录 Antigravity（AGY）`2.43.1`，确认需要让**所有已授权的 operator 设备**在桌面会话中发送文本，再执行以下命令。只用 Codex 或只看 AGY 历史时可跳过。

```sh
~/.local/bin/tapmyagent agy-enable
~/.local/bin/tapmyagent status
```

看到「AGY 桌面续聊 已连接」后，在手机打开未归档的普通项目原会话。等待历史同步、桌面空闲且上一轮已有可见回复，再发送纯文本。每条最多 8192 个 UTF-8 字节。续聊沿用桌面模型和工具权限，可能消耗模型用量并在 Mac 上执行操作。

## 命令速查

下表将 `~/.local/bin/tapmyagent` 简写为 `tapmyagent`。如果终端找不到命令，可使用完整路径，或在当前终端将安装目录加入 `PATH`。

```sh
export PATH="$HOME/.local/bin:$PATH"
```

### 运行与诊断

| 命令 | 用途和影响 |
| --- | --- |
| `tapmyagent status` | 查看登录自启、服务状态。运行中还会显示 AGY 状态，检查 TLS 与匿名访问拒绝。 |
| `tapmyagent doctor` | 检查桌面登录环境、依赖、证书、地址、Codex 共享实例和 AGY 索引。逐项查看输出。 |
| `tapmyagent check` | 与 `doctor` 等效。 |
| `tapmyagent engines` | 使用本机配置检查两种角色可见的引擎、状态和能力。实际连接以网关返回的目录为准。 |
| `tapmyagent start` | 启动网关，不新增登录自启设置。 |
| `tapmyagent install` | 启动网关并设置用户登录自启。首次部署程序文件另用安装脚本。 |
| `tapmyagent restart` | 先检查环境，再重启网关。已有设备授权保留，连接会短暂中断。 |
| `tapmyagent stop` | 停服并作废未兑换的配对码。保留设备授权、登录自启设置和 AGY 扩展。 |
| `tapmyagent logs` | 查看网关错误日志最后 30 行。 |
| `tapmyagent uninstall` | **会清除所有设备授权**，同时停服、移除登录自启和 AGY 扩展。保留安装文件。临时停服请用 `stop`。 |

### 配对、设备与扩展

| 命令 | 用途和影响 |
| --- | --- |
| `tapmyagent pair` | 生成操作设备配对码。Codex 权限允许执行任务，仅用于可信设备。 |
| `tapmyagent pair --read-only` | 生成仅能查看 AGY 的配对码。 |
| `tapmyagent devices` | 列出设备编号、角色和配对时间。 |
| `tapmyagent revoke 设备编号` | 撤销指定设备的全部入口，断开对应连接，同时作废未用的配对码。 |
| `tapmyagent agy-hooks-enable` | 续聊开启后配置原生事件和本轮控制。重新加载 AGY 生效。 |
| `tapmyagent agy-hooks-disable` | 关闭本轮控制并移除本项目的 Hook，保留续聊和配对。 |
| `tapmyagent agy-enable` | 注册并启用桌面续聊扩展。需要先启动网关。 |
| `tapmyagent agy-disable` | 停用并移除本扩展。不会取消已提交给桌面的任务。 |
| `tapmyagent agy-pending` | 列出待核对的消息 ID、会话前缀和状态。 |
| `tapmyagent agy-resolve 消息ID confirmed` | 仅限停服后人工确认已送达，记录结果，不重发。 |
| `tapmyagent agy-resolve 消息ID cancelled` | 仅限停服后确认未送达且没有在途请求，记录结果，不取消桌面任务。 |

**丢失手机时**，先用 `devices` 核对配对时间和角色，再把 `revoke` 后的占位符换成对应的 16 位设备编号。只删除手机里的服务器入口不会撤销 Mac 上的授权。重新配对前，移除该主机在当前应用内的旧入口。

## 配置文件和参数

### 应当修改哪份配置

| 场景 | 文件和生效方式 |
| --- | --- |
| 仓库默认值 | [server/config.json](../server/config.json)，由 TapMyAgent 网关和 Android 预览构建共同读取。 |
| 本机覆盖 | 在仓库创建 `server/config.local.json`，只写需要变更的字段。该文件已被 Git 忽略。 |
| 已安装的网关 | 读取 `~/Library/Application Support/TapMyAgent/server/` 下的同名配置文件。安装脚本只复制一次，修改仓库不会自动同步。 |

例如，要在另一台 Mac 使用内网地址 `192.168.1.50`，在安装和构建前按实际地址填写。若已有覆盖文件，只合并所需字段。

```json
{
  "host": "192.168.1.50",
  "port": 8393
}
```

### 参数一览

| 参数 | 仓库默认值 | 含义 |
| --- | --- | --- |
| `host` | `10.130.0.141` | Mac 可绑定、手机可达的地址。填 IPv4 或主机名，不带协议或端口。 |
| `port` | `8393` | 监听端口，JSON 整数，范围 1–65535。 |
| `bun` | `~/.bun/bin/bun` | 运行网关和桌面扩展的 Bun 可执行文件。 |
| `node` | `~/.volta/bin/node` | 连接 Codex 共享实例的 Node 可执行文件。 |
| `shared` | `~/Library/CodexSharePilot` | 现有 Codex 共享目录，提供 `server.sock`、`tls.pem` 和 `tls.key`。 |
| `engines` | 自动检测 | 可选的引擎 ID 白名单，例如 `["codex"]`、`["agy"]` 或 `["codex","agy"]`。显式配置后暂时不可用的引擎保留为离线。空数组关闭所有引擎。 |
| `tlsDirectory` | 与 `shared` 相同 | 独立指定网关证书和密钥目录，文件名为 `tls.pem`、`tls.key`。 |
| `desktopHome` | `~/.gemini` | AGY 数据、配置和 `antigravity/bin/agentapi` 所在目录。 |
| `desktopPlist` | `/Applications/Antigravity.app/Contents/Info.plist` | 读取 AGY 桌面版本的文件。 |
| `desktopVersion` | `2.43.1` | 已适配的桌面版本，仅读取默认配置，无法通过本地覆盖跳过检查。 |

路径必须是绝对路径或以 `~/` 开头。配置文件中不要写 `$HOME`。证书和密钥由运行网关的用户拥有，不能是符号链接，也不能授予组或其他用户访问权限。

### 改动后如何生效

网关安装后，可在 Mac 打开下面的文件编辑本机覆盖项。保存时保留其他已有字段，文件内容必须是合法 JSON。

```sh
nano "$HOME/Library/Application Support/TapMyAgent/server/config.local.json"
```

- **修改地址或端口后**，重启网关并按新地址配对。Android 接受有效的 WSS 端口，端口变化无需重新构建。预览版使用私有证书时，主机变更仍需同步信任规则。变更 engines 后重启网关，已配对设备自动更新目录。
- **更换证书时**，确认证书覆盖实际主机名或 IP。共享目录的 `tls.pem`、新版安装目录的 `mac-public.pem` 和 Android 的 `android/app/src/preview/res/raw/codex_share.pem` 应一致。同步公开证书后重启网关并重建 APK。私钥 `tls.key` 只保留在 Mac 共享目录。
- **修改运行时路径时**，Bun、Node 路径会写入登录项，扩展也记录 Bun 路径。若出现「已有其他登录项」或「已有其他同名扩展」，先核实原安装与配置，避免直接覆盖。

## 从 test.10 至 test.13 更新

先运行 `tapmyagent agy-pending` 核对未完成的回执。备份安装目录，更新其中的 `server/src/` 和 `server/tapmyagent`，保留安装时写入的 Python 解释器首行、执行权限、网关配置、证书和设备数据库。管理脚本已修正重启时对刚关闭连接的端口检查。依赖没有变化。

重启网关后运行 `tapmyagent status` 和 `tapmyagent engines`，确认可用引擎都有 `activity.groups`、`activity.snapshots` 和 `activity.search`。手机覆盖安装 test.16 后可在侧边栏切换「聊天记录」和「按项目」，无需重新配对。回退时需要将客户端和网关同时还原到匹配的版本。

## 从 test.9 更新

先在旧客户端核对所有待处理回执并保存需要的草稿。停止旧网关后备份安装目录。test.10 依赖未变化，可以将同版源码中的 `server/src/` 和 `server/tapmyagent` 更新到已安装的 server 目录，保留安装脚本写入的 Python 解释器首行、执行权限、本机配置、证书和设备数据库。安装脚本用于首次部署，不覆盖已安装的网关。

重启后先执行 `tapmyagent engines`，再安装新版 APK 并配对。确认新设备可用后，按设备编号撤销不再使用的旧授权。仅重启旧网关不会加载工作区中的新代码。

## 首次安装新版网关

### 准备环境和安装文件

准备 macOS 桌面用户、Python 3.13 或更高版本、Bun 和网关 TLS 文件。使用 Codex 时还需要 Node 和现有共享实例的套接字。安装脚本不会创建 Codex 共享实例或签发证书。

根据上一节配置地址并核对 Android 预览版公开证书。进入本机仓库根目录，运行安装脚本和诊断。若使用更高版本的 Python，替换解释器名称。

```sh
cd ~/wwwroot/tapmyagent
python3.13 -I scripts/setup-server.py
~/.local/bin/tapmyagent doctor
```

脚本安装程序、锁定依赖和管理命令，遇到已有安装会停止，不会自动启动服务、启用自启或注册扩展。此时显示「网关已停止」属于正常情况。

### 启动并检查服务

确认同地址、同端口上的旧网关已经停止。需要保留旧安装时，先看[切换与回退](#切换与回退)。启动后按[手机配对](#用现有网关配对)选择权限。

```sh
~/.local/bin/tapmyagent start
~/.local/bin/tapmyagent status
```

### 重新构建预览版

如需重新构建手机端，在已配置离线 Android 工具链的仓库根目录执行以下命令。产物为 `android/app/build/outputs/apk/preview/app-preview.apk`。

```sh
./scripts/android.sh --offline :app:assemblePreview
```

## 切换与回退

两套网关默认使用端口 `8393`，同一地址上只能启动一套。它们在 `~/Library/Application Support/` 下的 `MacAIServer/` 和 `TapMyAgent/` 目录分别保存 `devices.sqlite` 和 `gateway.log`。设备授权与待核对回执不会自动迁移。

1. 核对旧网关的待处理消息，确认没有在途请求。停用旧桌面扩展，停止旧网关，并检查旧登录项，避免下次登录时占用端口。需要保留原设备授权时不要卸载旧网关。
2. 若尚未安装 TapMyAgent，先[准备环境和安装文件](#准备环境和安装文件)。在 Mac 上执行 `tapmyagent doctor`、`tapmyagent start` 和 `tapmyagent status`。需要登录自启时，用 `tapmyagent install` 代替 `tapmyagent start`。
3. 按[手机配对](#用现有网关配对)选择权限。需要续聊时，执行 `tapmyagent agy-enable`。TapMyAgent 的登录项标识为 `com.tapmyagent.server`，扩展标识为 `tapmyagent-continuation`。

**回退到旧网关时**，先用 `tapmyagent agy-pending` 核对消息，确认没有在途请求。若已启用扩展，执行 `tapmyagent agy-disable`。随后用 `tapmyagent stop` 停止网关。停服会保留登录自启设置，请检查登录项，避免端口冲突。恢复旧网关后，若原手机入口和设备授权都还在，可直接使用。

## 核对续聊回执

test.22 会自动查询原回执。旧版手机如显示「核对」，先在原会话点击 **核对** 并保留草稿。不要换入口重复发送。若仍无法确认，在对应网关运行 `agy-pending`，对照 Mac 上同一会话的完整历史和任务状态。

| 回执 | 含义 |
| --- | --- |
| `sending` | 正在提交，先等待。 |
| `submitted` | 已提交给桌面，等历史同步确认。 |
| `unknown` | 结果暂时无法判定，不代表发送失败。 |

只有确定没有在途请求、且能判断消息是否送达时，才停止对应网关，使用 `agy-resolve` 标记结果。已送达选 `confirmed`，确定未送达选 `cancelled`。使用 **消息 ID**，不要填设备编号或会话前缀。完成后执行 `start`，回手机重新打开会话等待自动确认。无法判断时保留待核对状态。

## 常见问题

| 现象 | 优先检查 |
| --- | --- |
| 终端找不到 `tapmyagent` 命令 | 在 Mac 上运行 `~/.local/bin/tapmyagent status`。若能运行，按[命令速查](#命令速查)设置 `PATH`。若尚未安装，参见[首次安装](#首次安装新版网关)。 |
| 地址不可用或端口占用 | 确认 Mac 的 VPN 地址，运行 `tapmyagent status` 查看网关状态。可用 `lsof -nP -iTCP:8393 -sTCP:LISTEN` 查看默认端口的监听进程。 |
| 手机连不上或证书不匹配 | 核对 VPN、手机预填地址、端口和证书。换过地址或证书时确认安装的是重新构建的 APK。 |
| 配对码无效或已添加此主机 | 使用最新生成的码，核对 5 分钟时限。若主机重复，先核对本机是否已配对，确需重新配对时再删除两个旧入口。 |
| 看不到 Codex | 先看 `devices` 是否为 `viewer`。若为 `operator`，用 `doctor` 检查共享实例和 `server.sock`。 |
| AGY 只读或项目不可见 | 依次确认设备角色、桌面登录状态、适配版本、扩展连接和会话是否空闲。桌面版本不兼容会暂停读取。 |
| 已安装但启动失败 | 用对应网关的 `doctor`、`status` 和 `logs` 排查。若提示文件权限异常，核对属主、访问权限和符号链接。 |

实现参考：[管理命令](../server/tapmyagent) · [安装脚本](../scripts/setup-server.py) · [网关配置](../server/src/config.ts) · [AGY 续聊协议](continuation.md) · [服务端验证](../server/README.md#验证)
