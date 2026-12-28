# Codex Android 代码审查

审查版本为 [hebo6/codex-android v0.1.6](https://github.com/hebo6/codex-android/tree/8227b6b55c635b74ff9804ff39043c81de0593ca)，提交 `8227b6b`。重点是用手机通过 VPN 操作 Mac 上的 Codex。未改动仓库和运行中的服务。

**先修错投任务，再修重连和运行状态。** 错投可能让 Codex 在另一个项目中执行指令。后两项直接影响手机在弱网下能否继续跟进任务。SSH 首次配对也值得修，当前使用直连的用户可以跳过它。

| 优先级 | 问题 | 证据 |
| --- | --- | --- |
| P1 | ① 换项目后可能沿用上一次失败任务的会话 | 用模拟仓库复现 |
| P1 | ② 首次打开会话失败，点重连仍可能停留在失败页 | 界面和连接调用链 |
| P1 | ③ 追加指令清空活动状态，迟到的回执能把已完成任务改回运行中 | 状态函数复现 |
| P2 | ④ 恢复会话期间突发事件可能再次断开连接 | 现有测试与代码路径 |
| P2 | ⑤ 服务器页无法直接确认 SSH 指纹，代理页测试可能使用旧配置 | 手机截图与代码路径 |
| P2 | ⑥ 刷新会话后仍保留旧模型与推理强度 | 状态函数复现 |
| P2 | ⑦ 合法的音频工具输出导致整页详情解析失败 | 本机协议与解析测试 |
| P2 | ⑧ 大文件预览与保存的大小检查过晚 | 代码与协议检查，未做手机内存压测 |

## ① 切换项目后，消息可能发到旧项目

[NewTaskViewModel.kt 第 177–229 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/home/NewTaskViewModel.kt#L177) · [第 76–82 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/home/NewTaskViewModel.kt#L76) · [HomeScreen.kt 第 264 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/home/HomeScreen.kt#L264)

在项目 A 用快捷短语启动任务。线程创建成功、第一条消息发送失败后，快捷短语分支只显示错误，保留了 `createdThreadId`。在同一新任务页切到 B，下一次提交会优先使用缓存 ID。此时界面显示 B，任务实际发到 A。普通消息的草稿迁移也失败时有相同风险。

**复现结果**　用模拟仓库使首次发送失败，切换目录后改发普通消息。记录到选中目录为 `/projectB`，创建目录列表只有 `/projectA`，两次发送目标均为 `thread@/projectA`。没有向真实项目发任务。

**建议**　把已创建的线程绑定到服务器、规范化目录和建会话时的选项。只有显式重试同一次提交且参数一致时才复用。目录切换或放弃重试时清掉引用，保留用户输入。对网络超时先核对消息是否已被服务端接收。

**验收**　覆盖 A 失败后切 B、A 原地重试、切换模型、普通消息草稿迁移失败四种情况。检查实际提交的线程 ID 和目录。

## ② 网络恢复了，首次打开失败的会话仍可能打不开

[ChatViewModel.kt 第 145–215 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/chat/ChatViewModel.kt#L145) · [ChatScreen.kt 第 523 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/chat/ChatScreen.kt#L523) · [CodexApp.kt 第 420 行](codex-android/app/src/main/java/com/hebo/codex/ui/CodexApp.kt#L420) · [CodexRepository.kt 第 485–496 行](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L485)

在 VPN 尚未就绪时首次打开会话，刷新失败会移除刚创建的会话状态。页面连接按钮只触发服务器重连。原来的加载协程已结束，`conversationJob` 仍非空，且连接状态回到 Connected 时没有重新打开当前会话。错误页只显示“无法打开会话”。退出再进入会触发生命周期重载。

**建议**　增加“重新打开会话”操作。把连接恢复和当前会话加载作为两步处理。以活跃任务而非非空引用防重入，完成时按任务身份清理引用。仅对仍可见且首次加载失败的页面自动重试一次，保留草稿。

**验收**　关闭 VPN 后打开未缓存会话，恢复网络并点重连，无需切页即可显示历史。重复点击只能产生一个有效订阅。

## ③ 追加指令误重置同一回合

[CodexRepository.kt 第 576–610 行](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L576) · [ConversationEvents.kt 第 81–105 行](codex-android/app/src/main/java/com/hebo/codex/domain/ConversationEvents.kt#L81) · [ChatScreen.kt 第 2333–2361 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/chat/ChatScreen.kt#L2333)

`turn/start` 和 `turn/steer` 成功后都构造 `TurnStarted`。对正在运行的同一回合追加要求也会清空计划和活动条目。追加失败时又会把整个会话标为失败并设置 `isRunning=false`，可能让仍在执行的任务失去停止按钮。

**复现结果**　向带计划和活动条目的运行中状态重复发送同一 ID 的开始事件，得到 `plan=null`、`activeItemKeys=[]`。模拟完成通知先到、同 ID 回执后到，回合从已完成变回 `IN_PROGRESS`。这是对事件顺序的模拟，未测量实际网络发生频率。

**建议**　追加成功仅确认提交。开始事件按回合 ID 去重，已完成回合不被旧回执覆盖。区分“补充消息未送达”与“原任务失败”，冲突时重新读取服务端状态。

**验收**　重复、迟到、追加失败三种路径都要校验计划、停止按钮、活动条目和最终状态。

## ④ 恢复期间有事件积压窗口

[CodexRepository.kt 第 1047–1061 行](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L1047) · [第 1113–1186 行](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L1113) · [AppServerConnection.kt 第 288 行](codex-android/app/src/main/java/com/hebo/codex/data/remote/AppServerConnection.kt#L288) · [现有溢出测试](codex-android/app/src/test/java/com/hebo/codex/data/remote/AppServerConnectionTest.kt#L98)

连接建立后依次恢复保留的会话、加载运行中回合详情及后台终端，完成以后才启动事件消费。此时队列上限为 256。现有测试验证了无消费者时第 257 条事件导致连接失败，并记录诊断日志。真实重连时若正在持续输出，可能重复触发该路径。

**建议**　先启动按连接代次隔离的事件接收，再按会话恢复快照、顺序合并增量。优先处理问答与审批，避免丢弃或重复应用事件。另将 [全局会话锁内的网络请求](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L467) 移至按会话隔离的加载任务，避免一个慢请求阻塞其他项目。

**验收**　模拟两个会话并行输出，在历史加载期间注入 300 条增量及一条审批。验证连接不掉线、正文无重复、审批出现一次。

## ⑤ 首次连接和代理测试的交互不一致

[ServerEditorViewModel.kt 第 108–123 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/servers/ServerEditorViewModel.kt#L108) · [ProxyViewModels.kt 第 241–258 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/proxies/ProxyViewModels.kt#L241) · [ProxyScreens.kt 第 272–326 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/proxies/ProxyScreens.kt#L272) · [CodexRepository.kt 第 319–351 行](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L319)

服务器页把未确认指纹转换成普通错误，只能点“完成”。代理页才会弹出确认框，而且需要已保存的代理和目标服务器。编辑代理后直接测试时，代码只传 ID，读取的是已保存配置，用户输入的新地址、端口或凭据可能没有参与测试。

**建议**　统一两个入口的测试结果与确认框。测试当前表单快照，明确展示实际目标。用户确认后按该快照重试，主机或端口变化后重新确认。在保存前就允许测试，减少往返。

**验收**　全新安装可以从添加服务器页面完成首次确认。编辑主机后立刻测试应连接新主机，取消确认不会记录密钥。

## ⑥ 会话刷新后模型配置过期

[ConversationItems.kt 第 118–136 行](codex-android/app/src/main/java/com/hebo/codex/domain/ConversationItems.kt#L118) · [CodexRepository.kt 第 1756–1761 行](codex-android/app/src/main/java/com/hebo/codex/domain/CodexRepository.kt#L1756) · [ChatViewModel.kt 第 785 行](codex-android/app/src/main/java/com/hebo/codex/ui/screens/chat/ChatViewModel.kt#L785)

服务端快照包含模型、服务等级、推理强度和审批选项。刷新函数仅复制部分字段，继续保留旧配置。给旧状态传入模型和强度均已变化的新快照，测试结果仍为旧模型和旧强度。下一轮草稿又会从会话状态读取默认值。

**建议**　更新服务端配置字段，把本地显式选择独立保存。没有手动覆盖时采用新快照，避免覆盖编辑中的草稿。

**验收**　在另一端切换模型后刷新手机会话，分别验证未修改草稿和已手动选择模型的草稿。

## ⑦ 音频工具输出阻断历史加载

[ProtocolMapper.kt 第 189–201 行](codex-android/app/src/main/java/com/hebo/codex/data/remote/ProtocolMapper.kt#L189) · [第 1101–1109 行](codex-android/app/src/main/java/com/hebo/codex/data/remote/ProtocolMapper.kt#L1101) · [ConversationTurnDetails.kt 第 8–20 行](codex-android/app/src/main/java/com/hebo/codex/domain/ConversationTurnDetails.kt#L8)

本机 Codex CLI 0.174.0 导出的协议允许动态工具输出包含 `inputAudio`。解析器只处理文字和图片。向 `threadItemPage` 提供含该类型的一页数据，复现了 `ProtocolException: 未知动态工具输出类型：inputAudio`。已完成回合可能无法打开详情，运行中回合还可能影响恢复。

**建议**　增加音频占位显示，明确标注类型，避免把音频数据放进正文。将有效样本加入协议测试，覆盖同一页中音频前后均有文字的情况。

## ⑧ 大文件超限之前已经完整传输

[AppServerApi.kt 第 324–365 行](codex-android/app/src/main/java/com/hebo/codex/data/remote/AppServerApi.kt#L324) · [第 439–444 行](codex-android/app/src/main/java/com/hebo/codex/data/remote/AppServerApi.kt#L439)

当前先完整获取 Base64 字符串，再检查 16 MiB 预览和 256 MiB 下载上限。分块解码时整段字符串已在内存中。举例来说，256 MiB 文件仅 Base64 内容就约 341 MiB，尚未计入 JSON 或界面开销。

**建议**　读取本机协议已有的 `fs/getMetadata.sizeBytes`，大小已知时提前拒绝超限请求。大小缺失时明确提示，保留接收后的检查。优先在手机端使用保守的下载上限。当前 `fs/readFile` 只接受路径，分段下载需要服务端配合。

**验收**　模拟 20 MiB 文件，点击预览不应调用 `fs/readFile`。检查空文件、临界值、大小未知及下载中断。

## 验证范围

- 本地用 JDK 21 和 Kotlin 2.4.0 独立编译并运行仓库中 `domain`、`data/remote`、`util` 的 41 个测试类，**218 项全部通过**。临时测试环境补充了版本常量和 Android 注解占位，抽出了两个纯函数。项目的 Gradle 配置指定 Kotlin 2.3.10，本地独立测试与完整 Android 构建有差别。
- 额外测试使用模拟仓库和简化的生命周期环境运行新任务提交逻辑，并对原有的状态函数、协议解析器输入构造样本。没有向用户的 Mac 提交真实任务。
- 核对了本机 Codex CLI 0.174.0 导出的实验性 JSON Schema。该提交的 [上游 Build](https://github.com/hebo6/codex-android/actions/runs/37099777547) 和 [Release](https://github.com/hebo6/codex-android/actions/runs/37099777255) 记录均为成功。
- 本机只有 Android platform-tools，缺少项目要求的 SDK Platform 37。未在本机运行完整 Gradle 构建、Compose 界面测试或鸿蒙真机测试。上游构建通过无法排除上述状态和交互问题。
