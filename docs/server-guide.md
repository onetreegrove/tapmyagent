# TapMyAgent 服务端命令与配置手册

适用版本为 Android `0.1.6-test.9` 与 macOS 网关。**只换了手机上的 APK，可以沿用已安装的网关。** 请用已登录 Mac 桌面的同一普通用户打开终端或 SSH，所有命令都在 Mac 上执行，无需 `sudo`。

[手机配对](#用现有网关配对) · [常用命令](#命令速查) · [配置](#配置文件和参数) · [首次安装](#首次安装新版网关) · [切换与回退](#切换与回退) · [回执](#核对续聊回执) · [排障](#常见问题)

## 用现有网关配对

本机原有网关的命令是 `~/.local/bin/ai-server`。如果已经安装新版，以下步骤改用 `~/.local/bin/tapmyagent`。两者默认都使用 `8393` 端口，同一地址上只启动一套。

### 1. 确认网关状态

```sh
~/.local/bin/ai-server status
```

若提示「网关已停止」，执行下面的启动命令。若已显示「网关已运行」，直接进行配对。断开 SSH 不会停止已启动的网关。

```sh
~/.local/bin/ai-server start
```

### 2. 选择手机权限

**只选一种配对方式。** 每次生成新码都会作废之前未使用的码。配对码为 32 位小写十六进制字符，5 分钟内可用一次。请勿转发、截图或写进配置文件。

| 需求 | 生成配对码的命令 | 授权范围 |
| --- | --- | --- |
| 自己的手机 | `~/.local/bin/ai-server pair` | `operator` 可完整操作 Codex，启用扩展后还能续聊 AGY |
| 只查看 Antigravity | `~/.local/bin/ai-server pair --read-only` | `viewer` 只能查看 AGY，不能发消息或访问 Codex |

### 3. 在手机上连接

1. 手机接入能访问 Mac 的 VPN 或内网，打开「TapMyAgent 测试」。
2. 进入 **侧边栏 → 添加服务器 → Mac 双引擎**。主机名称可以保留「我的 Mac」。
3. 核对地址。当前预览版默认是 `wss://10.130.0.141:8393`。只填根地址，保留端口，不加 `/pair`、`/codex`、`/agy` 或查询参数。
4. 粘贴终端最后一行的配对码，点 **配对并保存**。默认授权会出现「我的 Mac · Codex」和「我的 Mac · AGY 桌面」。只读授权只显示后者。

新应用与原「Codex 测试」可共存，首次使用需独立配对。同一台手机已有可用入口时，日常启动网关无需重新配对。

### 4. 可选开启 AGY 续聊

在 Mac 上打开并登录 Antigravity（AGY）`2.43.1`，确认需要让**所有已授权的 operator 设备**在桌面会话中发送文本，再执行以下命令。只用 Codex 或只看 AGY 历史时可跳过。

```sh
~/.local/bin/ai-server agy-enable
~/.local/bin/ai-server status
```

看到「AGY 桌面续聊 已连接」后，在手机打开未归档的普通项目原会话。等待历史同步、桌面空闲且上一轮已有可见回复，再发送纯文本。每条最多 8192 个 UTF-8 字节。续聊沿用桌面模型和工具权限，可能消耗模型用量并在 Mac 上执行操作。

## 命令速查

下表使用新版命令。旧网关将命令开头的 `tapmyagent` 换成 `ai-server`。如提示找不到命令，可直接写完整路径，或在当前终端执行一次以下命令。

```sh
export PATH="$HOME/.local/bin:$PATH"
```

### 运行与诊断

| 命令 | 用途和影响 |
| --- | --- |
| `tapmyagent status` | 查看登录自启、服务状态。运行中还会显示 AGY 状态，检查 TLS 与匿名访问拒绝。 |
| `tapmyagent doctor` | 检查桌面登录环境、依赖、证书、地址、Codex 共享实例和 AGY 索引。逐项查看输出。 |
| `tapmyagent check`、`tapmyagent engines` | 当前版本与 `doctor` 等效。 |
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
| 仓库默认值 | [server/config.json](../server/config.json)，由新版网关和 Android 预览构建共同读取。 |
| 本机覆盖 | 在仓库创建 `server/config.local.json`，只写需要变更的字段。该文件已被 Git 忽略。 |
| 已安装的新版网关 | 读取 `~/Library/Application Support/TapMyAgent/server/` 下的同名配置文件。安装脚本只复制一次，修改仓库不会自动同步。 |
| 旧版 test.9 网关 | 旧版入口 `ai-server` 使用内置地址和路径，不读取新版仓库的覆盖文件。 |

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
| `desktopHome` | `~/.gemini` | AGY 数据、配置和 `antigravity/bin/agentapi` 所在目录。 |
| `desktopPlist` | `/Applications/Antigravity.app/Contents/Info.plist` | 读取 AGY 桌面版本的文件。 |
| `desktopVersion` | `2.43.1` | 已适配的桌面版本，仅读取默认配置，无法通过本地覆盖跳过检查。 |

路径必须是绝对路径或以 `~/` 开头。配置文件中不要写 `$HOME`。证书和密钥由运行网关的用户拥有，不能是符号链接，也不能授予组或其他用户访问权限。

### 改动后如何生效

例如，新版网关安装后，可在 Mac 打开下面的文件编辑本机覆盖项。保存时保留其他已有字段，文件内容必须是合法 JSON。

```sh
nano "$HOME/Library/Application Support/TapMyAgent/server/config.local.json"
```

- **修改地址或端口后**，同步修改仓库和已安装新版网关的本地配置，执行 `~/.local/bin/tapmyagent restart`，再重新构建并安装预览版。Android 会校验编译时端口，预览版的证书信任规则也与主机绑定。旧入口仍记录原地址，按需重新配对。
- **更换证书时**，确认证书覆盖实际主机名或 IP。共享目录的 `tls.pem`、新版安装目录的 `mac-public.pem` 和 Android 的 `android/app/src/preview/res/raw/codex_share.pem` 应一致。同步公开证书后重启网关并重建 APK。私钥 `tls.key` 只保留在 Mac 共享目录。
- **修改运行时路径时**，Bun、Node 路径会写入登录项，扩展也记录 Bun 路径。若出现「已有其他登录项」或「已有其他同名扩展」，先核实原安装与配置，避免直接覆盖。

## 首次安装新版网关

### 准备环境和安装文件

准备 macOS 桌面用户、Python 3.13 或更高版本、Bun 和 Node。确认已有 Codex 共享实例、套接字和对应的 TLS 文件。安装脚本不会创建 Codex 共享实例或签发证书。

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

| 项目 | 旧版网关 | 新版网关 |
| --- | --- | --- |
| 命令 | `~/.local/bin/ai-server` | `~/.local/bin/tapmyagent` |
| 数据目录（位于 `~/Library/Application Support/`） | `MacAIServer/` | `TapMyAgent/` |
| 登录项标识 | `com.local.mac-ai-server` | `com.tapmyagent.server` |
| AGY 扩展标识 | `mac-ai-continuation` | `tapmyagent-continuation` |

两套网关各自维护 `devices.sqlite` 和 `gateway.log`。设备授权与待核对回执不会自动迁移。切换时不要同时对同一桌面会话发送消息。

1. 在原网关执行 `status` 和 `agy-pending`，确认没有未处理或在途消息，记下登录自启、扩展状态。
2. 原网关已启用续聊时先执行 `agy-disable`，然后执行 `stop`。该操作保留原设备授权。旧登录项若仍开启，下次登录可能再次占用端口。
3. 在目标网关执行 `doctor`、`start`、`status`，需要续聊再执行 `agy-enable`。按需用 `pair` 或 `pair --read-only` 生成新码，按手机提示完成配对。
4. 回退时交换原网关和目标网关，按相同顺序处理。旧手机入口和旧授权都保留时可直接使用，否则重新配对。

## 核对续聊回执

手机显示「核对」时，先在原会话点击 **核对** 并保留草稿。不要换入口重复发送。若仍无法确认，在对应网关运行 `agy-pending`，对照 Mac 上同一会话的完整历史和任务状态。

| 回执 | 含义 |
| --- | --- |
| `sending` | 正在提交，先等待。 |
| `submitted` | 已提交给桌面，等历史同步确认。 |
| `unknown` | 结果暂时无法判定，不代表发送失败。 |

只有确定没有在途请求、且能判断消息是否送达时，才停止对应网关，使用 `agy-resolve` 标记结果。已送达选 `confirmed`，确定未送达选 `cancelled`。使用 **消息 ID**，不要填设备编号或会话前缀。完成后执行 `start`，回手机再次核对。无法判断时保留待核对状态。

## 常见问题

| 现象 | 优先检查 |
| --- | --- |
| 终端找不到 `tapmyagent` 命令 | 配对命令在 Mac 上执行。若只安装了旧网关，用 `~/.local/bin/ai-server pair`。 |
| 地址不可用或端口占用 | 确认 Mac 的 VPN 地址，再看两套网关的 `status`。可在 Mac 执行 `lsof -nP -iTCP:8393 -sTCP:LISTEN` 查看监听者。 |
| 手机连不上或证书不匹配 | 核对 VPN、手机预填地址、端口和证书。换过地址或证书时确认安装的是重新构建的 APK。 |
| 配对码无效或已添加此主机 | 使用最新生成的码，核对 5 分钟时限。若主机重复，先核对本机是否已配对，确需重新配对时再删除两个旧入口。 |
| 看不到 Codex | 先看 `devices` 是否为 `viewer`。若为 `operator`，用 `doctor` 检查共享实例和 `server.sock`。 |
| AGY 只读或项目不可见 | 依次确认设备角色、桌面登录状态、适配版本、扩展连接和会话是否空闲。桌面版本不兼容会暂停读取。 |
| 已安装但启动失败 | 用对应网关的 `doctor`、`status` 和 `logs` 排查。若提示文件权限异常，核对属主、访问权限和符号链接。 |

实现参考：[管理命令](../server/tapmyagent) · [安装脚本](../scripts/setup-server.py) · [网关配置](../server/src/config.ts) · [AGY 续聊协议](continuation.md) · [服务端验证](../server/README.md#验证)
