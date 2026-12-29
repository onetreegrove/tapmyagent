# TapMyAgent · Android 客户端

TapMyAgent 是连接 Mac 上 Codex 和 Antigravity 的原生 Android 客户端，基于上游 [Codex Android](https://github.com/hebo6/codex-android) 开发。通过网关自动发现已授权引擎。

> [!WARNING]
> 本项目不是 OpenAI 官方产品，与 OpenAI 没有关联或背书
>
> 项目目前处于早期开发阶段，功能和兼容性可能随 Codex app-server 演进而调整

## 网关预览版

test.20 沿用支持 `activity.search` 的 test.16 网关。新建和已有的 Codex 会话中，输入 `@` 只查询已安装且可用的应用与插件，输入 `$` 只加载技能。关键词在手机本地筛选。

首次打开长对话直接显示最新消息。重新进入时优先恢复上次阅读位置。上翻、长按消息或打开消息操作时会暂停跟随，点下箭头回到最新回复。

- 点击左上角菜单打开聊天列表。点击会话标题打开提问目录，可在已加载的提问和回复里搜索，或加载更早的记录。点每轮消息旁的「…」复制、引用或从该轮继续。可用操作取决于引擎和设备权限。
- 打开侧边栏的「…」选择「跨引擎与正文搜索」，按需开启「全部引擎」「搜正文」或限定项目、运行状态和草稿。搜索时显示每个引擎的进度，每个匹配会话返回一处命中。正文检索需逐批读取历史，随时可以停止。
- 从任务中心切换查看全部或单个引擎的任务。长按会话可置顶、静音、标为未读。已完成或失败的结果要等会话位于前台且已滚到底部才会自动标为已读。
- 编辑时可以全屏输入、撤销、重做、管理项目常用语。支持图片附件的会话还可从剪贴板粘贴图片，预览后手动发送。
- 缓存按网关和引擎隔离，使用 Android Keystore 加密。每个引擎最多保留 12 个会话，每个会话最多 60 轮近期文字，过长时截取末尾。离线可阅读缓存并编辑草稿。重新连接只同步会话，不自动重发。可从侧边栏「…」清除本引擎的阅读缓存和搜索记录，草稿和常用语会保留。

点击侧边栏底部的服务器名称切换引擎或查看各引擎任务数。可在侧边栏按「聊天记录」或「按项目」查看当前引擎的会话。两种视图共用搜索和会话入口，每个引擎单独记忆上次选择和各组开合状态。点击标题展开或收起，可批量操作。组内显示完整计数，每次加载 20 条。搜索时的视图和折叠选择只在搜索中生效，退出搜索后恢复原选择。翻页期间目录发生变化时，客户端会重新加载分组并恢复已请求的页数。Codex 复用 Mac 上的共享实例，Antigravity 支持查看桌面项目、原会话和普通项目文本续聊。启用 Mac 端扩展后，操作设备可在空闲会话发送消息，运行时发送的消息在本机排队。点「任务详情」查看步骤、工具变更、文件、产物、子代理、统计和技能与扩展。输入框展开后点模型名选择下一轮模型。下文的审批、中断、新建和附件操作适用于 Codex。

[架构与验收](../docs/architecture.md) · [手机配对和回退](../server/README.md) · [项目构建入口](../README.md)

## 截图

以下为改名前的界面，部分截图中仍显示原名称。

| 页面 | 深色模式 | 浅色模式 |
| --- | --- | --- |
| 会话与流式活动 | <img src="docs/images/conversation.png" alt="TapMyAgent 深色模式会话页面" width="300"> | <img src="docs/images/conversation-light.png" alt="TapMyAgent 浅色模式会话页面" width="300"> |
| 侧边栏最近会话 | <img src="docs/images/recent-conversations.png" alt="TapMyAgent 深色模式侧边栏最近会话" width="300"> | <img src="docs/images/recent-conversations-light.png" alt="TapMyAgent 浅色模式侧边栏最近会话" width="300"> |
| 限额圆环详情 | <img src="docs/images/rate-limit-details.png" alt="TapMyAgent 深色模式限额圆环展开详情" width="300"> | <img src="docs/images/rate-limit-details-light.png" alt="TapMyAgent 浅色模式限额圆环展开详情" width="300"> |

## 项目状态

- 最低支持 Android 8.0（API 26）
- 正式版应用 ID 为 `com.tapmyagent.android`，预览版为 `com.tapmyagent.android.preview`。两者与改名前的应用可共存，首次使用请重新配对
- app-server WebSocket 传输本身仍是实验性接口，不建议用于生产环境

## 功能

- 添加、编辑、删除并切换多台网关及其引擎
- 使用 Android Keystore 加密保存设备凭证
- 按项目组织、搜索、恢复、重命名、分叉、归档和删除会话
- 保存新任务和会话草稿，并选择服务端项目目录提交任务。原生项目调整主目录后可继续编辑草稿。找不到原项目时，可从「项目草稿」打开待恢复草稿，重新选择项目后发送。目标项目已有草稿时会提示，避免覆盖
- 流式展示回复、推理、计划、命令执行、文件修改和工具活动
- 在历史消息内快捷回复异步提问，并接收后台提问通知
- 排队发送下一回合消息，撤销待发送消息或撤回到草稿编辑
- 按文件查看本轮汇总差异，并区分终端输入与命令输出
- 查看子代理的任务、状态与结果，打开子会话并返回父会话
- 处理命令、文件、权限审批、用户问题和 MCP 确认请求
- 配置模型、推理强度、人格、审批策略、审批者和沙箱权限
- 支持设备图片、图片地址、Skills、Apps、Plugins、快捷短语和 Shell 输入
- 预览、保存和分享服务端文件与图片
- 查看账号、使用额度和 Token 用量，并管理 Skills、Plugins 与 MCP 服务
- 支持任务完成与待审批通知
- 自动适配浅色和深色主题

## 使用要求

- 运行应用需要 Android 8.0 或更高版本
- 服务端使用支持 [gateway-v1 和 agent-v1](../docs/engine-protocol.md) 的 TapMyAgent 网关
- Android 设备需要能够通过 WSS 访问网关，预览版的私有证书信任规则仅应用于配置的主机

## 配对

按 [Mac 网关说明](../server/README.md#手机连接) 在服务器端运行 `tapmyagent pair`，在侧边栏添加服务器。填写名称、WSS 根地址、一次性配对码，可按需选择代理。测试连接不会消耗配对码。已配对的主机可在侧边栏刷新目录、切换引擎或编辑代理。

test.10 移除了 Codex 直连和旧配对协议。升级前先核对待处理消息，保留需要的草稿。升级后需重新配对，旧授权需在服务端单独撤销。

## 构建

从项目根目录运行 `./scripts/android.sh` 可使用本机离线环境完成测试和预览构建。在本目录单独开发时，使用以下环境和命令。

- 本机已配置 JDK 21
- Android SDK 37
- 使用本目录提供的 Gradle Wrapper，无需单独安装 Gradle

构建 Debug APK

```bash
./gradlew :app:assembleDebug
```

生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`

通过 Android SDK Platform Tools 安装 APK

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

运行单元测试

```bash
./gradlew :app:testDebugUnitTest
```

## 连接异常排查

生产版本通过 Logcat 的 `TapMyAgentConnection` 标签记录连接失败、非主动断开、请求超时和会话恢复失败，正常连接、消息收发和主动取消不记录

```bash
adb logcat -d -v threadtime 'TapMyAgentConnection:W' '*:S'
```

日志包含连接编号、服务器内部 ID、失败阶段与耗时、恢复进度、待响应请求数及事件消费状态，同一连接的终止异常只记录一次，同类请求超时或恢复失败按连接和操作限频至每分钟一次，不输出地址、Token、消息正文、请求参数或原始异常消息

## 协议

客户端使用省略 `jsonrpc` 字段的 JSON-RPC 2.0 消息，并在每条连接上完成 `initialize` 和 `initialized` 握手

承载 Android 连接的 WebSocket 传输由上游标记为 experimental 和 unsupported

协议详情参见 [Codex App Server 文档](https://learn.chatgpt.com/docs/app-server) 和 [Codex app-server 源码](https://github.com/openai/codex/tree/main/codex-rs/app-server)

## 技术栈

- Kotlin 2.3 与 Android Gradle Plugin 9 内置 Kotlin
- Jetpack Compose 与 Material 3
- Navigation Compose 类型安全路由
- Coroutines 与 StateFlow
- Room 与 DataStore Preferences
- Android Keystore AES-GCM
- Java-WebSocket
- kotlinx.serialization JSON

## 工程结构

```text
app/src/main/java/com/tapmyagent/android
├── data/local     本地数据库、服务端配置与 Token 加密
├── data/remote    WebSocket、JSON-RPC 与协议映射
├── domain         仓库、会话状态与业务模型
└── ui             Compose 页面、组件与主题
```

## 许可证

本项目基于 [Apache License 2.0](LICENSE) 开源
