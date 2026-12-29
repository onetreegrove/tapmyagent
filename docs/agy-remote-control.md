# AGY Remote Control 与 TapMyAgent P2 可行性

以下为 test.22 调研基线。test.23 实现与验收情况见[续聊文档](continuation.md)。

范围为 Mac 上的 Antigravity App 2.43.1 普通项目，希望保留原项目 ID、原会话 ID 和历史。核对了本机 App、CLI 1.6.4、随桌面安装的 `agentapi --help` 及各子命令帮助、[test.22 现状](continuation.md)和 Google 官方文档。本轮未启用远控、安装 Hook、发送消息或变更配对。下文的实现建议尚未通过本机联调。

## 接入边界

- [Remote Control](https://antigravity.google/docs/remote-control/?tab=app) 让官方手机端或浏览器操作本机。个人账号可用，符合条件的工作账号还需要管理员开放。官方登录和设备授权独立于 TapMyAgent 配对。[Remote Agents](https://antigravity.google/docs/mobile/getting-started/) 在云端运行，选中相同仓库也不能证明接回了 Mac 会话。
- [手机端](https://antigravity.google/docs/mobile/workflows/)支持打开官方生成的 `/r/`、`/remote/` 链接。可以从 Android 调起官方客户端或浏览器。设备链接可能只打开主机。需要用桌面会话菜单生成的链接验证能否定位到原会话。[CLI 示例](https://antigravity.google/docs/remote-control/?tab=cli)中的实例 ID 和会话参数只描述 CLI，不能据此拼接 App 地址。不要把配对链接写入日志、消息或诊断包。
- 已查文档未发现供第三方控制桌面原会话的 Remote Control 客户端 API。WebRTC 是传输方式。[ACP](https://antigravity.google/docs/ide/extensions/acp/) 明确排除 App 和 IDE 保存的会话，加载、恢复或分叉会返回 `-32002`。[SDK](https://antigravity.google/docs/sdk/sessions/) 描述的是按存储目录恢复 SDK 会话。两者都不作为桌面续聊入口。

## 逐项判断

| P2 | TapMyAgent 可采用的方案 | 仍需验证或受限之处 |
| --- | --- | --- |
| 官方远控 | 打开官方提供的主机或会话链接 | 没有确认能自动取得每条会话的链接，也没有公开的完整远控协议可直接接入 |
| 指定项目新建 | 官方手机端选本机仓库、目录、分支或工作树。扩展可在自己的专属项目新建任务 | [Sidecars](https://antigravity.google/docs/sidecars/) 的 `workspace_uris` 授予目录访问，不能指定已有普通项目 ID。目录相同仍需核验项目归属 |
| 图片及附件 | [官方手机端](https://antigravity.google/docs/mobile/workflows/)对已配对主机每轮最多 10 个文件或图片，每个最多 20 MiB，合计最多 80 MiB | 本机 `send-message` 只提供文本，`@` 路径不等于附件。该额度不适用于网关 |
| 运行中补充 | 先测 `send-message --as-user` 是否遵从[桌面排队设置](https://antigravity.google/docs/settings/)。另可试 [PreInvocation](https://antigravity.google/docs/hooks/) 返回 `injectSteps[].userMessage`，文档明确会留在历史中 | 若没有下一次调用，补充内容可能未送达。需核对历史展示、去重和回执，不能同时走两条发送路径 |
| 技能和工作流 | 官方手机端支持 `/` 技能、工作流和远控 MCP 提示。分别验证 Sidecar 是否触发技能和 [`/run-workflow`](https://antigravity.google/docs/dynamic-workflows/) | 手机当前只插入文本。看到命令回显不能证明执行。[旧工作流](https://antigravity.google/docs/migration/workflows-to-skills/)已弃用，不建议自建解析器 |
| 中断 | [PreInvocation 或 PostInvocation](https://antigravity.google/docs/hooks/) 可返回 `terminationBehavior: "terminate"`，界面可显示“请求在下一步停止” | 仅在相应回调发生时生效。无法保证立即打断正在执行的命令、审批等待或后台任务。`Stop` 是结束回调 |
| 手机审批 | [官方手机端](https://antigravity.google/docs/mobile/workflows/)可批准、拒绝、回答问题和确认计划 | `PreToolUse` 在权限判断前运行，无法由此确认已有待审批卡片。不要模拟原生审批或用自动放行替代用户决定 |
| 重命名、归档、分叉 | 保留归档只读浏览。桌面 App 支持从完成的回合[分叉](https://antigravity.google/docs/fork/) | 本机没有对应的 `agentapi` 写入命令。`send-message --title` 设置消息标题。官方分叉文档仅承诺本地会话，未确认手机入口 |
| 实时双向事件 | [Hooks](https://antigravity.google/docs/hooks/) 覆盖会话启动、模型调用和工具执行前后、执行结束，可触发订阅刷新，按 `rootConversationId` 聚合子代理 | 能做阶段更新和有限的反向控制，未发现逐字流、审批请求 ID 或完整双向事件订阅。保留快照和断线恢复 |
| 自动化 | 使用 [AGY 本地自动化](https://antigravity.google/docs/commands/automation/)或 [Sidecar schedule](https://antigravity.google/docs/sidecars/)。可以先显示任务及运行结果 | 复用的是自动化自己的历史。通过 `/automation` 创建默认每次新开，可要求复用。原生创建后默认暂停，权限和启用由 AGY 管理 |

## 推荐验证顺序

1. **事件先行。** 在隔离测试项目启用原生 Hook，只转发会话标识、事件类型、步骤序号、结束原因与 `fullyIdle` 等必要字段。不要转发原始输入、工具参数和完整日志。沿用 [网关](../server/src/gateway.ts) 的订阅鉴权及 [桌面服务](../server/src/desktop-service.ts) 的快照比对。用事件触发刷新，保留 800 ms 轮询兜底。验证子代理结束、后台命令未结束、事件丢失和网关断线时不会误报完成。
2. **补充消息。** 用一次性会话、唯一标记，分别在 Queue 和 Send Immediately 下验证原生投递。记录该标记是在当前轮、下一轮、还是完全没有出现。若改测 Hook，单独运行，限定目标会话及当前轮次，过期即失效。[现有回执](../server/src/continuation.ts)按固定步骤核对，[桌面写入](../server/src/desktop.ts)要求空闲，运行中可能插入其他步骤。只放开空闲限制会造成误判。以原会话仅追加一次且模型采纳为验收标准，结果未知不重发。
3. **请求停止。** 分别测试多步调用、长命令和等待审批。记录收到请求、回调生效、执行循环结束和完全空闲。未触发回调时不能报告已停止，下一轮不能继承上轮请求。用户和工作区 Hook 超时或出错默认可继续执行，不能用作强制安全边界。
4. **官方交接与命令验证。** 区分设备链接和会话链接，验证返回 TapMyAgent 后能同步官方操作且不重复投递。用可辨识的测试技能检查 AGY 实际加载记录，工作流以原生运行记录为准。未验证的能力不向手机声明可用。
