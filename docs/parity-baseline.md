# Android 功能对齐基线与验收记录

2026-12-31 · [任务清单](main-parity.md) 4.0 · 原生版 `9f48ad5` · Tauri 基线 `044a260`

## 4.0.1 源码核对

下表记录起点差异。原生版文件位于 `android/app/src/main/java/com/tapmyagent/android/`，可用 `git show 9f48ad5:路径` 查阅。客户端入口、网关声明和实际引擎行为分别核对。下表的“可转发”仅说明网关存在转发路径，具体引擎版本仍需联调。

| 任务 | 原生参照或协议 | Tauri 基线及下一步 |
|---|---|---|
| 4.1.1 | NewTaskViewModel、AppServerApi · `project/list`、`thread/start` | 网关已有项目列表和 Codex `thread.create`，缺客户端新建入口。先选项目和目录，确认创建结果后再发首条消息。创建结果未知时不可自动再建。 |
| 4.1.2–4 | AppServerApi、Engine · `thread/name/set`、归档、`thread/fork`、权限选项 | 现有列表固定 `archived:false`，搜索仅覆盖已加载内容。网关有 `activity/search`，Codex 可转发管理请求。AGY 的 `thread.archives` 只据此开放归档读取，不据此推断写权限。 |
| 4.2.1 | AppServerApi、ChatViewModel · `turn/steer`、`turn/interrupt` | Codex 补充输入已走 `expectedTurnId`，已有单次操作标识。基线只缺中断，本次实现见下文。 |
| 4.2.2–3 | ThreadQueuePanel、QueueWithdrawalCoordinator · `thread/queue/add、list、delete` | Codex 运行时可转发，客户端现已支持文本队列。AGY 适配层的 list 返回空数组，未提供 add/delete，不能标为支持。 |
| 4.2.4 | ChatApprovals、RequestAnswers、DesktopLiveBar | 已有 Codex 审批与回答、AGY 追问和停止。补真实引擎回归，区分暂停本地跟踪与停止桌面执行。 |
| 4.3.1–2 | RoomDraftRepository、ReadingCache | 已支持独立开启未发草稿和阅读缓存，见下表。 |
| 4.3.3–4 | ConversationNotifications、NetworkRecovery | 现有任务列表和重连可复用。已增加 Android 通知通道与点击回查，覆盖已接入的任务。原生本地通知不代表应用被终止后仍有远程推送。 |
| 4.4.1–3 | ChatMarkdownTable、ChatImagePreview、RemoteFileViewer | 已有代码复制和变更片段。缺富文本、附件及远程文件查看。Codex 可转发文件请求，AGY 按 `desktop.files` 判断可读性。 |
| 4.5.1–4 | InputResources、QuickPhraseStore、AppServerApi | 已有路径引用。网关声明 Codex 应用、插件、技能及命令能力，AGY 有 `input/slashSkills`。缺对应选择、执行和短语管理入口。 |
| 4.6.1–3 | ConversationGoals、SubAgentsPanel、TurnDiff | 可复用任务跟踪和 Changes 组件。补目标、子任务、后台命令、活动详情和轮次汇总。 |
| 4.7.1–4 | ServerHubViewModel、AccountFeatureMapper、DailyTokenUsageChart | Codex 声明 `account.read`，AGY 有条件提供 `desktop/quota`。缺账号、用量和扩展界面。读取权限不等于允许登录或管理。 |
| 4.8.1–2 | ProxyScreens、ConnectionDiagnostics | 当前支持 WSS 直连和分阶段错误提示。缺代理配置、认证与完整诊断面板。 |
| 4.9.1–4 | AppUpdates、server-rs/src/cli/{updates,migration}.rs | 保留本地构建和升级演练。缺客户端更新、网关在线更新与旧服务迁移工具，发布流程另验。 |
| 5.1–4 | 原生版 docs/roadmap.md | 双厂商、双 Mac、系统权限、版本组合与连续试用均为待验证项。 |

网关依据见 [引擎目录](../gateway/src/engines.rs)、[协议转发](../gateway/src/gateway.rs)、[项目与搜索](../gateway/src/activity.rs)和 [AGY 适配](../gateway/src/agy.rs)。只读配对不能访问 Codex。客户端和网关均需校验权限。

## 4.0.2 覆盖安装与待核对消息

使用 Android 12L ARM64 测试环境、独立包 `com.tapmyagent.client.rehearsal` 和回环 WSS 模拟服务。安装前核对同批三个 APK 的 SHA-256。仅用合成 Codex 协议消息，不连接真实账号、Mac 会话或模型。

| 路径 | 写入版本 → 首次恢复版本 | 观察结果 |
|---|---|---|
| 升级 | 1000（98cf60e）→ 1001（21d0b0c） | 一次发送，恢复显示 OK-upgrade，再次重启未触发恢复 |
| 回退 | 1001（21d0b0c）→ 1002（98cf60e） | 一次发送，恢复显示 OK-rollback，再次重启未触发恢复 |

复测步骤如下。

1. 从 [同批演练包](../client/README.md#保留凭据的升级演练) 安装 1000，勾选加密保存，以操作角色配对一次。先发送 upgrade，完成这条路径后再在 1001 发送 rollback。
2. 模拟服务收到 `turn/start` 后保存 `clientUserMessageId`，立即断开且不返回回执。自动重试期间不提供对应轮次，等界面显示“核对结果”。
3. 强停，覆盖安装下一版本。仅在 `thread/resume.initialTurnsPage` 返回带原 `userMessage.clientId` 的完成轮次，普通历史查询始终返回空页，防止误把列表刷新当成恢复成功。
4. 核对完成正文和待核对栏消失，再强停重启。两条路径合计一次配对、两个不同发送标识、两次提交。再次重启未重复恢复。测试后移除端口转发，卸载本次安装的演练包。

这组 APK 共用相同的凭据读写代码，验证范围为同一设备和同一格式。没有验证不同格式降级、跨包迁移或真实桌面端投递。

## 4.0.3 存储与兼容性

| 数据 | 当前格式与生命周期 | 回退注意事项 |
|---|---|---|
| Android 加密文件 | [AndroidBridge.java](../client/src-tauri/mobile/AndroidBridge.java) 的 `gateway.v1`，12 字节 IV 加密文及认证标签，Keystore 密钥，AtomicFile 写入 | 文件名中的 v1 与内部 JSON 版本独立。不同应用包不共用密钥。 |
| 配对列表 | [profiles.rs](../client/src-tauri/src/connection/profiles.rs) 可读无版本的单配对记录，写入 `version: 2` 和 gateways 数组。首项为当前已保存配对。 | 未知版本、重复标识、无法解析的待核对记录拒绝整份恢复。临时配对不写盘。 |
| 待核对发送 | 每个网关一条可选 pending，与配对一起写入。含引擎、会话、正文、clientId、可选 turnId、revision 与模型选择。 | 先写记录再提交。Codex 无回执时按 clientId，有回执时按 turnId 核对。不得按正文重发。 |
| 草稿、模型偏好、阅读内容 | Android 已保存的配对可独立启用 drafts、reading 两份 v1 加密文件。按本地配对 UUID 分文件，文件名用作附加认证数据。 | 默认关闭。旧版忽略这些文件。未知版本停读停写并提示清理，不阻断凭据和回执恢复。 |

[固定 v2 样本测试](../client/src-tauri/src/connection/profiles.rs)对比读写前后完整 JSON，覆盖两台同设备 ID、同会话 ID 网关的独立待核对记录、切换重启、未知版本和损坏记录。下次改变格式时保留样本，并用旧二进制实测新记录。

## 4.2.1 Codex 中断

跟踪中且无待处理审批或问题时，选择“中断本轮”并核对会话。客户端将一次性操作标识绑定到配对、连接、会话和轮次。请求受理后继续等待最终快照，断线只恢复跟踪。暂停跟踪不会中断 Mac 任务。

在 client 目录运行 `bun test tests` 和 `bun run build`。在 client/src-tauri 运行 `cargo test --locked --lib`。构建调试网关后在 client 运行 `bun smoke.ts`。本次前端 23 项、Rust 单测 32 项、隔离联调 2 项通过。中断联调使用模拟 Codex WSS，校验仅一次中断、正确的 threadId 和 turnId、回执与最终状态。真实桌面中断和 Android 界面操作纳入 4.2.4、5.3。

## 4.1.1 新建 Codex 会话

2026-12-31 在三个环境分别验证。没有访问真实会话或调用付费模型。

| 验证范围 | 结果 |
|---|---|
| [前端状态测试](../client/tests/turn.test.ts)及浏览器模拟 Tauri | 重复点击只提交一次，保留原会话草稿。创建回执丢失时不发送，首条发送被拒时将草稿留在新会话。360 和 1024 像素宽度下均可从空列表创建，目录错误可更正，结果不明后禁用提交。 |
| [Rust 客户端](../client/src-tauri/src/connection/codex/create.rs)与[回环 WSS](../client/smoke.ts) | 只读配对与已有待核对记录均不能创建。验证项目分页、目录失效、丢失创建回执，以及同一连接上一次创建、一次首条发送和最终历史读取。 |
| 本机 Codex CLI 0.174.0 的 app-server | 使用临时 CODEX_HOME、新建测试项目与本机模拟模型，经标准输入输出验证目录元数据、项目列表、会话创建和首条发送。工作目录和项目 ID 一致，模型收到一次请求，历史包含原始 clientId 和完成回复。 |

设备端通过实际 Mac 网关发起新任务、锁屏后恢复及桌面同步显示仍需在阶段 5 验证。

## 4.1.2 会话管理与项目分组

2026-12-31 完成隔离验证。写操作仅对授权的 Codex 操作配对开放。AGY 依网关能力提供目录、归档阅读和搜索。

| 验证范围 | 结果 |
|---|---|
| [目录与定位测试](../client/tests/directory.test.ts)、浏览器模拟 Tauri | 用 114 条合成会话，在 360 和 1024 像素宽度下验证同名项目分组、选择第 108 条后清空搜索、归档只读、恢复草稿及跨引擎同 ID 的历史消息定位。修复清空搜索后选中项所在组被折叠的问题。 |
| [Rust 会话操作](../client/src-tauri/src/connection/codex/manage.rs)与[回环 WSS](../client/smoke.ts) | 模拟重命名已生效或未生效时丢失回执，以及归档后断线。核对原会话，写入只执行一次。另验证只读 AGY 项目目录和公开正文检索。 |
| 本机 Codex CLI 0.174.0 的 app-server | 用临时 CODEX_HOME、项目目录和本机模拟模型创建测试会话。重命名、归档、读取归档历史、恢复后核对原 ID 和项目均通过。 |

在 client 运行 `bun test tests`、`bun run build` 和 `bun smoke.ts`，在 client/src-tauri 运行 `cargo test --offline --locked --lib`、`cargo fmt --check` 和 `cargo clippy --offline --locked --lib --tests -- -D warnings`。前端 30 项、Rust 单测 36 项、隔离联调 4 项通过。Android 真机与实际 Mac 网关联动留待阶段 5 验证。

## 4.1.3 Codex 会话分支

2026-12-31 参照原生版 `ForkTurns.kt`、`ChatViewModel.kt` 和 `AppServerApi.kt` 验证完整分支和历史分支。使用临时项目和本机模拟模型，没有修改实际用户会话。

| 验证范围 | 结果 |
|---|---|
| [轮次选择测试](../client/tests/fork.test.ts)及浏览器模拟 Tauri | 360 和 1024 像素宽度下验证顶部、侧栏和提问旁入口，跨页选择、连续提交、草稿隔离、运行中只选已结束的轮次、刷新后显示来源。新建、归档恢复及搜索定位回归通过。 |
| [Rust 客户端](../client/src-tauri/src/connection/codex/fork.rs)与[回环 WSS](../client/smoke.ts) | 拦截只读配对、失效轮次、尚在执行的轮次和最新轮次已变化的请求。模拟返回错误范围和丢失回执，均未重复创建。 |
| 本机 Codex CLI 0.174.0 的 app-server | 从两轮合成对话创建完整分支及截至第一轮的历史分支，分别得到两轮和一轮。仅在历史分支续聊，原会话和完整分支仍保留原有两轮 ID。列表中来源字段为空时，单独读取元数据可获得原会话 ID。 |

前端 32 项、Rust 单测 37 项、隔离联调 5 项通过。生产构建、Rust 格式检查及 Clippy 通过。分支与原会话共用工作目录。分支位置提示未落盘。实际 Mac 网关和 Android 真机联动留待阶段 5 验证。

## 4.1.4 Codex 权限模式

2026-12-31 参照原生版 `PermissionMode.kt`、`PermissionControl.kt` 和 `AppServerApi.kt` 完成隔离验证。本机偏好与模型选择一样仅保存在内存中，尚未实现原生版跨进程记忆。

| 验证范围 | 结果 |
|---|---|
| [权限偏好](../client/tests/permissions.test.ts)、[发送与恢复](../client/tests/turn.test.ts)及浏览器模拟 Tauri | 验证按配对与会话隔离、完全放行二次确认、网关限制筛选、新会话默认值、实际权限不匹配时保留草稿、恢复时不重发覆盖。360 和 1024 像素宽度下通过 4.1 全流程回归。 |
| [Rust 权限处理](../client/src-tauri/src/connection/codex/permissions.rs)与[回环 WSS](../client/smoke.ts) | 校验五种显式预设与两种协议格式、拒绝只读设备和受限模式、识别自定义设置。覆盖早于发送回执的权限更新及其他会话同类事件。初始权限并入受理回执或恢复快照后，中断联调恢复通过。 |
| 本机 Codex CLI 0.174.0 的 app-server | 临时 CODEX_HOME 与回环模拟模型创建只读会话，先沿用只读，再切换手动审批，最后切回只读。三轮后分别恢复会话，沙箱、审批策略和审批人均与预期一致。没有在真实用户会话启用完全放行。 |

前端 36 项、Rust 单测 39 项、隔离联调 6 项通过。生产构建、Rust 格式检查和 Clippy 通过。Android 真机与用户 Mac 网关联调仍待验证。

## 4.2 队列与控制回归

- 在临时 CODEX_HOME 运行 Codex CLI 0.174.0，接入本机等待信号的模型服务。第一条执行中，第二条入队，按返回 ID 撤回并读回空列表。释放第一条后只有一个已完成轮次、一次模型请求。未操作实际用户会话。
- [Rust 队列测试](../client/src-tauri/src/connection/codex/queue.rs)配合 [WSS 联调](../client/smoke.ts)验证只读拒绝、过期、重复提交、跨页顺序、内容变化和丢失回执。[前端测试](../client/tests/queue.test.ts)验证断线、延迟返回、重复点击、草稿保护和按标识核对。360 和 1024 像素窗口均完成两条入队、移回第二条、断网禁用和重连撤回第一条。
- Android 17 ARM64、WebView 145、调试包通过临时证书和操作码接入合成网关。Codex 先发送旧轮次审批，随后桌面抢先解决当前请求，手机仅回复下一条审批和一道问答。补充输入和中断都携带原轮次 ID。AGY 第一次停止过期，随后使用两个新操作标识追加及停止。撤权关闭队列并清空正文。逐项核对 9 次写入，含队列入队和移回。真实引擎早期记录见[路线图](roadmap.md)，本轮未在用户账号执行任务。

## 4.3 本机数据和提醒

1. 用临时 Android 17 模拟器和隔离 WSS 网关保存配对，打开草稿和阅读开关，选择测试模型并输入草稿。强停后检查免备份目录存在两份独立文件，找不到测试明文。用新增存储前的同签名、同版本号调试包覆盖安装，可恢复配对但看不到草稿。覆盖回新版后恢复草稿和模型。未测试跨包或降版本号安装。
2. 网关返回 503 时，从管理页查看离线只读正文。恢复后关闭两项开关，检查文件已删除。重启后草稿与模型选择均已清空。重新打开保存并移除配对，检查凭据和两份本地文件消失。[容量、同 ID 隔离与格式测试](../client/tests/local.test.ts)。
3. 在已授权的模拟器接入合成 Codex 轮次后返回桌面。审批提醒只显示一次，断线重新订阅后同一请求仍只有一个通知，桌面处理后消失。息屏时分别送达待回答与最终状态。亮屏解锁后验证默认文案隐藏内容，开启预览时仅显示引擎与失败状态。点击两种提醒均按原 ID 查询并定位会话，网关没有收到任何回答或提交。
4. 通过系统弹窗拒绝通知后，任务列表仍可查看并处理审批。直连模拟器宿主的临时 WSS，确认默认网络从 Wi-Fi 变为 LTE。最初连续断开连接时系统曾冻结后台进程，回到前台才恢复。增加与跟踪生命周期绑定的前台数据同步服务后复测，切网后重新订阅，再强制断开仍能订阅原任务。熄屏超过 12 秒后仍收到待回答与完成通知。检查服务仅在已开启提醒的跟踪期间运行，任务结束和手动暂停后均退出。系统冻结、强停或限制服务后不保证持续同步，未覆盖厂商省电策略和长时间锁屏。

## 4.4 阅读和附件

- [Markdown 测试](../client/tests/markdown.test.ts)验证标题、列表、表格、未闭合代码块、HTML 转义和受限链接。Android 17 使用合成记录核对表格、代码复制、加载更早记录和未点击外部图片不加载。翻页沿用已有消息位置锚点。
- Android 系统文件选择器选取项目图标、移除、再选择。模拟目录仅支持文字时保留草稿和预览，没有投递。目录声明图片后，原条目发送一次且正文和图像类型均匹配。真实 Codex CLI 配合回环模型确认收到 input_image。无效 PNG 在 CLI 被转换为文字提示，现已增加客户端解码。隔离目录没有声明音频输入的模型，未通过真实音频投递验收。合成目录校验音频能力，缺少声明时客户端拒发。
- 网关在临时目录验证会话 ID、父级路径、链接和隐藏文件拒绝。Android 合成网关验证文本文件读取、拒绝错误、PNG 放大缩小、分享前再次读取与一致性检查。打开系统分享面板后取消，未将文件发送给第三方。

## 4.5 输入工具

- Android 17 临时模拟器使用合成 WSS 网关。依次选择应用、插件和技能，只显示可用资源。核对一次发送中的文字、两条 mention 和一条 skill。切到 AGY 后只见其技能及 run-workflow、automation，选择后插入草稿。旧网关按能力隐藏候选。[触发词测试](../client/tests/project.test.ts)
- 模拟器验证目标更新和清除、会话内审查未提交变更、压缩。Shell 取消保留原稿且没有写请求，确认时只发一次，展示输出和退出码。快捷短语在已保存配对上新增、编辑、插入、关闭后重读和删除。[输入测试](../client/tests/tools.test.ts)
- Codex CLI 0.174.0 使用独立 CODEX_HOME 和回环模型。确认技能目录结构，未登录时应用和插件返回空目录。核对目标设置、读取、清除、审查和压缩回执。只运行 echo QA-SHELL，确认 userShell 事件及完整历史里的目录、标准输出和退出码。真实已登录目录及 AGY 桌面识别留给联调。

## 4.6 执行详情

- Codex CLI 0.174.0 隔离会话验证 thread/read、parentThreadId 和 sourceKinds 组合查询，以及后台终端列表。对照 main 的 RuntimeStatusMapper，终端输入展示来自已跟踪轮次的 terminalInteraction 事件，未开放向任意 Mac 进程写入。只显示公开的推理摘要，不读取推理正文和工具参数。
- Android 17 合成网关用两条前八位相同的轮次检查文件汇总，分别为 2 个文件 +2 −2 和 1 个文件 +1 −1。仅展开一个文件。核对目标、计划、摘要、工具、后台命令与 PID，子会话和父会话往返定位。断开执行历史请求后显示错误，刷新后同一计划只显示一次。AGY 通过桌面步骤及阶段检查。真实多代理和长期重连留待交叉联调。[分组与活动测试](../client/tests/runtime.test.ts)

## 4.7 账号、额度与扩展

- 独立 HOME、CODEX_HOME 和文件凭据存储，Codex CLI 0.174.0 默认提供商。用合成 API Key 核对 account/read 从空账号变为 apiKey，退出后恢复空账号。未使用实际 API Key，未向模型提交任务。自定义模型提供商可能始终返回空账号，应以重新读取的结果为准。
- Android 17 模拟器通过临时 WSS 验证 ChatGPT 与设备码两种登录挑战，分别使用原 loginId 取消。验证 API Key 字段在提交后清空、退出成功、账号不可用时清除旧信息。切换到同设备 ID 的只读测试配对，即便测试网关仍声明账号能力，界面隐藏入口，没有账号读取请求。切回原网关不会直接展示先前资料。真实浏览器回调和设备码授权尚未验证。
- 合成 ChatGPT 账号和 AGY 额度按分钟数识别窗口，故意将周窗口放在 primary、5 小时放在 secondary。两组窗口、重置时间、每日用量和 AGY 部分估算分别展示。对照 main，Codex 支持消耗重置权益、向工作区管理员发送点数或限额申请。只核对二次确认及取消后的零请求，没有使用真实权益、发送邮件或重置额度。AGY 只读，没有这些操作。[协议测试](../client/src-tauri/src/connection/account.rs)
- 插件目录合并 plugin/list 和 plugin/installed。Android 合成网关核对详情、技能正文、模拟安装与卸载。未登录时提示需要 ChatGPT，模拟登录后核对检出、更新目标、删除的 remotePluginId，取消发布和删除不发送请求。长表单底部按钮首次测试超出屏幕，修正弹窗高度后通过。[权限与范围测试](../client/src-tauri/src/connection/plugins.rs)
- **4.7.4 阻断**　独立 Codex 返回空的本地市场，plugin/share/list 返回 chatgpt authentication required for remote plugin catalog。API Key 无法代替这个授权。下一步需在专用测试 Mac 会话中由账号持有人完成 ChatGPT 登录，使用允许管理的测试扩展核对真实目录、权限与状态刷新。验证前保留未完成标记。无需在聊天中提供密码、密钥或设备码。
