# Android 功能对齐基线与验收记录

2026-12-31 · [任务清单](main-parity.md) 4.0 · 原生版 `9f48ad5` · Tauri 基线 `044a260`

## 4.0.1 源码核对

下表记录起点差异。原生版文件位于 `android/app/src/main/java/com/tapmyagent/android/`，可用 `git show 9f48ad5:路径` 查阅。客户端入口、网关声明和实际引擎行为分别核对。下表的“可转发”仅说明网关存在转发路径，具体引擎版本仍需联调。

| 任务 | 原生参照或协议 | Tauri 基线及下一步 |
|---|---|---|
| 4.1.1 | NewTaskViewModel、AppServerApi · `project/list`、`thread/start` | 网关已有项目列表和 Codex `thread.create`，缺客户端新建入口。先选项目和目录，确认创建结果后再发首条消息。创建结果未知时不可自动再建。 |
| 4.1.2–4 | AppServerApi、Engine · `thread/name/set`、归档、`thread/fork`、权限选项 | 现有列表固定 `archived:false`，搜索仅覆盖已加载内容。网关有 `activity/search`，Codex 可转发管理请求。AGY 的 `thread.archives` 只据此开放归档读取，不据此推断写权限。 |
| 4.2.1 | AppServerApi、ChatViewModel · `turn/steer`、`turn/interrupt` | Codex 补充输入已走 `expectedTurnId`，已有单次操作标识。基线只缺中断，本次实现见下文。 |
| 4.2.2–3 | ThreadQueuePanel、QueueWithdrawalCoordinator · `thread/queue/add、list、delete` | Codex 运行时可转发，客户端缺队列。AGY 适配层的 list 返回空数组，未提供 add/delete，不能标为支持。 |
| 4.2.4 | ChatApprovals、RequestAnswers、DesktopLiveBar | 已有 Codex 审批与回答、AGY 追问和停止。补真实引擎回归，区分暂停本地跟踪与停止桌面执行。 |
| 4.3.1–2 | RoomDraftRepository、ReadingCache | 仅发送记录可持久化，未发草稿和阅读缓存见下表。 |
| 4.3.3–4 | ConversationNotifications、NetworkRecovery | 现有任务列表和重连可复用。缺 Android 通知通道、点击定位与后台同步验证。原生本地通知不代表应用被终止后仍有远程推送。 |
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
| 草稿、模型偏好、阅读内容 | 未发送草稿和选择仅在内存中按配对、引擎和会话区分。没有持久阅读缓存。 | 进程结束会丢失，4.3 新增存储时单独设计版本和删除规则。 |

[固定 v2 样本测试](../client/src-tauri/src/connection/profiles.rs)对比读写前后完整 JSON，覆盖两台同设备 ID、同会话 ID 网关的独立待核对记录、切换重启、未知版本和损坏记录。下次改变格式时保留样本，并用旧二进制实测新记录。

## 4.2.1 Codex 中断

跟踪中且无待处理审批或问题时，选择“中断本轮”并核对会话。客户端将一次性操作标识绑定到配对、连接、会话和轮次。请求受理后继续等待最终快照，断线只恢复跟踪。暂停跟踪不会中断 Mac 任务。

在 client 目录运行 `bun test tests` 和 `bun run build`。在 client/src-tauri 运行 `cargo test --locked --lib`。构建调试网关后在 client 运行 `bun smoke.ts`。本次前端 23 项、Rust 单测 32 项、隔离联调 2 项通过。中断联调使用模拟 Codex WSS，校验仅一次中断、正确的 threadId 和 turnId、回执与最终状态。真实桌面中断和 Android 界面操作纳入 4.2.4、5.3。
