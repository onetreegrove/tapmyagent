# TapMyAgent 引擎接入协议

本页描述网关契约。当前客户端已实现配对、发现、会话列表、文字历史，以及 [Codex](../client/src-tauri/src/connection/codex.rs) 与 [AGY](../client/src-tauri/src/connection/agy.rs) 的原会话发送与恢复、模型选择、Codex 审批与补充输入、AGY 本轮控制。其他能力按[路线图](roadmap.md)分阶段接入。设备授权由网关管理。客户端按本地配对 UUID、引擎 ID 和原会话 ID 隔离数据，显示名或在线状态变化不影响身份。

## 连接与发现

所有通道都使用同一网关根地址下的 WSS 和 Bearer 认证。发送带 ID 的 `initialize`，收到结果后发送 `initialized` 通知。以下表格列出通道及初始化结果。

| 路径 | 凭证 | 初始化结果 | 请求 |
| --- | --- | --- | --- |
| `/pair` | 32 位一次性配对码 | `{"protocol":"gateway-v1","channel":"pair"}` | `device/pair` 兑换设备 ID、token 和角色。单独握手不消耗配对码 |
| `/gateway` | 已配对设备 token | `{"protocol":"gateway-v1","channel":"gateway"}` | `engines/list` 返回当前设备的完整目录。设置 `subscribe: true` 可接收 `engines/changed` |
| `/engines/<id>` | 同一设备 token | `{"protocol":"agent-v1","engineId":"<id>"}` | 该适配器支持的会话方法 |

目录响应的 result 和变更通知的 params 使用同一结构。下面是只有一个只读引擎的示例。

```json
{
  "engines": [
    {
      "id": "example",
      "name": "Example",
      "protocol": "agent-v1",
      "status": "online",
      "capabilities": ["thread.list", "activity.groups", "activity.snapshots", "activity.search"]
    }
  ]
}
```

网关在订阅期间约每 8 秒检查一次目录，有变化时发送完整列表。空列表是有效结果。客户端应在重连后重新发现引擎。

- ID 必须唯一且匹配 `[a-z0-9][a-z0-9_-]{0,63}`。不要给不同数据源复用相同的 ID。
- 未获授权的引擎从目录中省略，直接连接相应路径也会被拒绝。客户端没有选择设备角色的逻辑。
- `online` 可用，`history` 表示离线但历史可读，`offline` 不可连接。适配器探测异常或超时会单独标记为离线。客户端应禁用未知协议、未知状态或缺少 `thread.list`、`activity.groups`、`activity.snapshots` 任一能力的条目。
- 服务端在每次请求时核对授权。适配器还应在执行写操作时重新检查设备权限、引擎状态和会话条件。

## agent-v1

历史数据结构沿用现有 app-server 风格的 JSON-RPC，会话提供原始 ID、标题、项目分组字段、状态和时间戳。适配器将上游协议转换为下列方法。参见 [Rust 客户端](../client/src-tauri/src/connection.rs)和 [AGY 适配器](../gateway/src/agy.rs)。

| 能力 | 适配器契约 |
| --- | --- |
| `thread.list` | 基础能力。实现 `thread/list`、`thread/loaded/list`、`thread/read`、`thread/resume`、`thread/turns/list`、`thread/items/list`、`thread/unsubscribe`。列表返回 data 和 nextCursor。只读快照将 canAcceptDirectInput 设为 false |
| `activity.groups` | 由网关为支持 `thread.list` 的引擎自动提供。客户端 通过 `activity/list` 取得时间与项目目录、分组计数和独立分页 |
| `activity.search` | 网关从授权会话中分批检索标题、项目或消息正文 |
| `activity.snapshots` | 由网关自动提供。分组和翻页请求可绑定到同一版目录 |
| `project.list` | 可选。设置 `nativeProjects: true`，实现分页的 `project/list`，返回 `data` 和 `nextCursor`。每个项目包含稳定的 `id`、`name` 和 `roots: [{path}]`，会话用 `projectId` 标记归属 |
| `thread.watch` | 在 resume 时订阅并在 unsubscribe 或断开时释放。poll 返回变化的 peer、threadId 和 state，由网关发送 `thread/changed`。状态为 changed、missing 或 unavailable |
| `message.receipt` | 支持 `message/receipt` 核对之前的提交。断线或写入暂不可用时仍应允许核对 |
| `message.submit` | 与 receipt 配套使用。可写的 resume 结果应返回 inputRevision 和 canAcceptDirectInput。按设备 ID 与 clientId 联合去重并保护会话版本。相同请求必须保持 threadId、revision、正文及模型选择一致，省略 model 与指定模型不同。缺少模型记录的旧请求只能使用 message/receipt 核对，禁止自动重发。见[回执实现](../gateway/src/agy/delivery.rs) |
| `thread.archives` | 允许通过 `thread/list` 的 archived 筛选查看归档，无归档写入权限 |
| `desktop.quota` | 仅操作设备。使用带 ID 的 `desktop/quota`，可传 `force: true` 手动刷新。独立于 `account.read`，不开放账号管理或额度重置。 |
| `desktop.control` | 仅操作设备且需续聊扩展和 Hook 开关。原生事件唤醒 thread/changed。thread/resume 的 desktopLive 提供 phase、tool、reason、fullyIdle、waiting 及可用时的一次性 key。desktop/inspect 的 events 返回脱敏事件。 |
| `desktop.automations` | desktop/inspect 的 automations 返回定时 Sidecar 摘要及运行会话引用，只读。 |
| `desktop.models` | 新版 Sidecar 完成能力协商后，`message/submit` 支持可选 model。未指定时沿用桌面默认模型 |
| `desktop.inspect` | operator 使用 `desktop/inspect`，传 threadId、section 和可选 query。section 支持 steps、changes、files、artifacts、agents、stats、resources，返回 data 列表 |
| `desktop.files` | operator 按 threadId 和 path 调用 fs/getMetadata 与 fs/readFile，网关从本机会话解析项目及产物目录 |
| `input.paths`、`input.slashSkills` | 可续聊设备独立声明路径和技能名文本补全，无需 `runtime.full`。分别通过 `input/paths`、`input/slashSkills` 传入 `threadId` 和 `query`，返回 `data: [{name}]`，客户端不指定根目录 |
| `input.files` | 输入 `@关键词` 时用 `fuzzyFileSearch` 搜索当前项目的文件与目录。选中后插入相对路径文本，不上传文件 |
| `input.apps`、`input.plugins` | `@` 分别调用 `app/installed`、`plugin/installed`，选中后发送 mention |
| `input.skills` | `$` 调用 `skills/list`，选中后发送 skill |
| `thread.goal`、`thread.review`、`thread.compact` | 已有会话分别提供 `/goal`、`/review`、`/compact`，对应 `thread/goal/*`、`review/start`、`thread/compact/start` |
| `thread.shell` | 消息首字符 `!` 进入 Shell 模式，执行 `thread/shellCommand` |
| `runtime.full` | 使用完整的 app-server 运行时，包括 turn/start、事件、反向审批请求、工具、队列和配置等。可通过 open 对接双向流。适配器应将握手结果规范化为 agent-v1 |
| `thread.create`、`model.select`、`account.read` | 运行时的新建任务、模型选择和账号信息功能，按实际能力分别声明。新建任务需要核对引擎能力 |

## 活动视图

[网关索引](../gateway/src/activity.rs) 按引擎连接分别缓存普通和归档列表。首载或刷新时遍历上游所有摘要页和可选的原生项目目录，不读取回合正文。视图切换、搜索和分页共用快照，断开连接后释放。新引擎只需满足基础历史接口，网关自动提供 `activity.groups`、`activity.snapshots` 和 `activity.search`。刷新期间收到新的刷新请求时，网关在本次读取结束后再扫描一次，合并等待中的刷新。

- `activity/list` 必传 `zoneId` 和 `dayStarts`。后者是手机所在时区今天、昨天、6 天前和 29 天前各自零点的 Unix 秒数，按自然日计算以处理夏令时。时间组依次为 `t:today`、`t:yesterday`、`t:week`、`t:month` 和 `t:older`。只显示非空时间组。手机端跨日或更换时区后重取目录、清空旧游标。
- 全局首屏返回 `projects` 和 `times`，各自包含稳定的 `key` 和完整的 `count`。项目还包含 `projectId`、`name`、`path`、`folders` 和 `lastActiveAt`，保留未归档目录中的空项目。全局前 50 条摘要用于任务中心等入口。所有摘要都有 `projectKey`、`projectName` 和 `timeKey`，按 `recencyAt` 或 `updatedAt` 倒序，同秒按原始会话 ID 升序。
- 每组使用自己的 `groupKey` 和 `cursor` 请求 `data` 和 `nextCursor`。网关接受 `limit` 1 到 100。游标绑定分组、时区、日期边界、搜索词 `searchTerm` 和归档范围 `archived`，刷新时设 `refresh: true`。搜索项目名和目录可命中整组，按标题搜索只统计匹配会话，并按各项目最新匹配会话的时间排序。
- 刷新可用 `knownSnapshot` 传入上次的版本。版本一致且摘要和项目均未变化时复用原 `snapshotId` 和分页游标，其余情况生成新版本。每页均返回该值，客户端在分组首载、翻页和定位会话时传回。刷新或重连后，旧版本请求和旧游标会收到 `reset: true`。客户端 重新拉取目录，丢弃旧游标和未经确认的行，按原请求深度重载已展开的分组。自动恢复只重试一次，之后可手动重试。
- `focusId` 对应的 `focus` 可定位组内分页之外的当前会话，不改变游标。客户端只把当前引擎的会话草稿 ID 列表放入 `draftIds`，不发送草稿内容。只有完整普通目录中缺失的 `missingDraftIds` 才在列表顶部单独显示。
- 手动开合按本地网关、引擎、视图和稳定分组标识保存，优先于自动定位。时间组初始展开，项目初始展开当前会话所在组，搜索时临时展开命中组。退出搜索恢复原选择。
- 归属优先使用原生 ID，缺少 ID 时按唯一精确匹配的根目录归入原生项目。没有唯一匹配时按完整 `cwd` 分组。项目名只用于展示。客户端把 `key` 当作不透明标识，原生项目新建任务时向 `thread/start` 传递 `projectId` 和工作目录。

## 会话检索

`activity/search` 首次请求传入 `query`，可选 `archived`、`project`（项目分组 key）、`running`、`ids`（只传草稿关联会话 ID）和 `text`。查询最长 256 个 UTF-16 代码单元。默认匹配标题、摘要、项目名和目录，空查询可用于筛选。正文模式要求非空关键词，按最新回合优先检索 `thread/turns/list` 的 `summary` 视图，仅匹配用户文本和公开回复。

每次最多处理 40 条摘要或 8 页回合，每页 20 轮。响应返回 `checked`、`total`、`skipped`、`nextCursor` 和 `data`。每个会话最多返回一条记录，包含 `id`、`title` 和 `project`，正文命中还包含 `turnId`、`itemId` 和 `snippet`。下一批只传 `cursor`。同一连接只保留最近一次检索的进度，游标单次有效，5 分钟后失效。停止时客户端不再请求下一批。跨引擎搜索由客户端并行调用各引擎的授权连接。

## 增加一个引擎

1. 在 [engines.rs](../gateway/src/engines.rs) 中实现本机探测、设备授权和目录描述，确保运行时与 CLI 的目录一致。描述方法只探测状态，不能创建会话或发送消息。
2. 在 [gateway.rs](../gateway/src/gateway.rs) 接入普通 RPC 或双向运行时，注册断连清理与订阅处理。配置了 engines 白名单的部署还需加入对应 ID。重启网关后已配对的客户端会重新发现目录。
3. 运行 `tapmyagent engines` 检查两种角色的目录。为[隔离联调](../client/smoke.ts)增加新引擎的数据，验证权限、列表和状态变化。
4. 若增加新的交互类型，需扩展客户端支持的能力。不要把未实现的功能声明为可用，也不要把上游任意地址交给 客户端 携带设备 token 访问。

## 路径与会话变更

[项目查询](../client/src-tauri/src/connection/project.rs)仅对操作设备开放。每次查询核对引擎能力。客户端界面传入引擎、会话和查询参数，不传搜索根目录。

- Codex 用 `thread/read` 核对 ID 和 `cwd`，以该目录为唯一的 `fuzzyFileSearch` 搜索根。AGY 由 `input/paths` 解析原项目。两者最多返回 24 个不同的相对路径，排除跨根、绝对路径、上级目录和控制字符。
- Codex 按需调用 `thread/turns/list`，使用 `itemsView: full`，按时间倒序每页 5 轮。Rust 只向变更面板返回 `status: completed` 的 `fileChange` 文件路径、类型、移动目标和差异。普通聊天仍用摘要。
- AGY 调用 `desktop/inspect`，传 `section: changes` 和 `includeEdits: true`。默认查询仍只返回摘要。在最近 500 条工具或错误记录内，按路径保留最近的成功写入。仅对通过项目文件访问检查的 `edit_file` 记录，按 `Target` 和 `Replacement` 生成可选 `diff`。每文件最多 64 KiB，总计最多 256 KiB，不返回工具参数原文。旧版缺少该字段时仍可读摘要。
- 变更面板每页最多接收 100 项，每项差异至多 96 KiB，每页差异合计至多 256 KiB。超限时省略正文或后续条目并提示。单次浏览最多 200 项或 20 页。审批仍使用原请求的完整差异和一次性标识。

## 模型选择

操作设备在引擎在线、可续聊并声明相应能力时调用 `model/list`，按 `nextCursor` 翻页。客户端最多读取 10 页，每页 100 项。目录重复游标或超出页数上限时提示重试。选择以 `model` 为准，`displayName` 只用于展示。

- Codex 需要 `runtime.full` 和 `model.select`。查询传 `includeHidden: false`，过滤隐藏项。新消息的 `turn/start` 可带 `model`，可选的 `effort` 必须来自该模型的 `supportedReasoningEfforts[].reasoningEffort`。提交前重新核对目录。
- AGY 需要 `desktop.models` 和续聊能力。网关从 `agy models` 读取制表符分隔的 ID 与名称，最多取 500 个不同的有效 ID。命令限时 12 秒，输出上限 128 KiB。成功缓存 60 秒，失败缓存 5 秒。无 CLI 或旧网关可能返回空目录。新消息的 `message/submit` 可带 `model`，支持别名或匹配 `^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$` 的 ID。强度可包含在 ID 中，不传独立的 `effort`。

未选择时省略模型字段。显式选择会随原请求保存在待核对记录中。断线恢复、接入已有轮次、审批和本轮控制均不再提交模型参数。

## 跨会话任务列表

[任务扫描](../client/src-tauri/src/connection/tasks.rs)复用各引擎已有的 `thread/list`，传入 `archived: false`，在同一连接上按 `nextCursor` 翻页。只保留 `status.type === "active"` 的会话摘要。Codex 的 `status.activeFlags` 中，`waitingOnApproval` 和 `waitingOnUserInput` 分别标记待审批和待输入。AGY 的 `desktopLive.waiting` 表示等待 Hook 处理控制请求，不能据此显示审批。

扫描不调用 `thread/resume`，也不声明接管人工审批。接入后以当前交互连接上的请求为准。不同会话可出现相同的请求 ID，暂停、取消和应答均按引擎及会话路由，连接内再核验轮次和一次性操作标识。

## Codex 审批与补充输入

仅在操作设备的 `runtime.full` 交互连接声明 `requiredHumanApproval`。[Rust 请求处理](../client/src-tauri/src/connection/codex/prompts.rs)按连接、会话和轮次校验反向请求，保留原始 JSON-RPC ID 类型。界面拿到一次性标识和展示内容。Rust 根据服务端提供的选项和问题 ID 生成答复。

| 方法 | 处理 |
| --- | --- |
| `item/commandExecution/requestApproval` | 展示命令、目录及附加权限。只提供 `availableDecisions` 允许的 `accept`、`decline`、`cancel`。不写入持久规则。 |
| `item/fileChange/requestApproval` | 通过同轮同项的 `item/started` 获取差异。未取得差异或请求包含 `grantRoot` 时不提供批准按钮。 |
| `item/permissions/requestApproval` | 仅可按请求原样授予本轮权限，或返回空权限。 |
| `item/tool/requestUserInput` | 答案按原问题 ID 放入 `answers`，每题一个字符串。无选项或允许其他答案时可填写文本。 |
| `serverRequest/resolved` | 按原请求 ID 移除待处理项。连接关闭时整批失效。 |
| `turn/steer` | 用户主动补充文字时携带 `expectedTurnId` 和唯一的 `clientUserMessageId`，校验返回的轮次。该请求不代替结构化答复。 |

## AGY 本轮操作

`desktop/quota` 返回 `updatedAt`（Unix 秒）、`rateLimitsByLimitId` 和可选的 `history`。模型组 ID 以 `agy:` 开头，名称使用官方 `limitName`。周窗口放在 `primary`，5 小时放在 `secondary`，只返回实际提供剩余比例的窗口。以 `usedPercent`、`windowDurationMins` 和可选的 `resetsAt`（Unix 秒）复用现有额度展示。并发读取合并，普通读取缓存 60 秒，手动刷新最短间隔 5 秒。仅应用活跃页面发起读取。失败不更新缓存时间，也不透传 CLI 输出。

`history.dailyUsageBuckets` 仅包含按 Mac 日期聚合的 `startDate` 和 `tokens`，文件不可读或触及扫描上限时标注 `partial`。会话恢复结果中的 `desktopModel` 可用于选择额度分组，不修改用户下一轮的模型设置。

`desktop/control` 只接受当前连接已订阅的普通项目顶层会话。传入 threadId、key、action。steer 另需 text，限制为 8192 UTF-8 字节。stop 不传 text。服务端按项目及最新用户步骤复核轮次，按调用序号检查连续性，等待上限 45 秒。offered 表示已向 Hook 输出操作意图，expired 表示失效。网络超时后结果未知，禁止自动重投。此调用与 message/submit 的持久回执和下一轮队列相互独立。

操作设备需有 `desktop.control`。在同一连接上通过 `thread/resume` 订阅后，从顶层 `desktopLive.key` 读取当前操作键。`waiting` 表示已有操作在等待 Hook。新一轮、断线、键变化或不完整的实时历史都会让旧操作入口失效。停止请求可在 `PreInvocation` 或 `PostInvocation` 处理，追加指令只在 `PreInvocation` 注入。

手机把空闲会话中匹配的 `Stop` 事件和 `TERMINAL_CUSTOM_HOOK` 作为停止依据。没有公开回复时，若最新轮次只剩用户消息，也可通过网关核验停止记录后签发的 `inputRevision` 确认。手机发起的原消息仍需独立核对 `message/receipt`。

### AGY 实时历史降级

AGY 的 `thread/resume` 响应可在顶层返回 `historyPartial: true`。这表示活动会话的实时步骤补读失败，已发布的索引历史仍可用。客户端提示最新消息可能不完整，后续成功同步后清除提示。无此字段时按原有协议处理。该字段不代表投递失败，不能据此重发。
