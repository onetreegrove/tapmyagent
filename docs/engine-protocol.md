# TapMyAgent 引擎接入协议

从 Android 0.1.6-test.10 起，服务器管理设备授权和引擎目录。Android 保存每台网关的一个设备凭证，连接、任务、草稿和回执按本地网关 UUID、稳定引擎 ID、原会话 ID 隔离。引擎显示名、顺序和在线状态的变化不改变会话身份。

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
      "capabilities": ["thread.list"]
    }
  ]
}
```

网关在订阅期间约每 8 秒检查一次目录，有变化时发送完整列表。Android 在前台订阅，每次建立引擎连接前重新发现，也可在服务器行手动刷新。连接失败时保留缓存并标记目录中断。空列表是有效结果，仍可管理主机。暂时失联不会清除草稿。只有删除整台主机才清理该主机的各引擎草稿。

- ID 必须唯一且匹配 `[a-z0-9][a-z0-9_-]{0,63}`。不要给不同数据源复用相同的 ID。
- 未获授权的引擎从目录中省略，直接连接相应路径也会被拒绝。客户端没有选择设备角色的逻辑。
- `online` 可用，`history` 表示离线但历史可读，`offline` 不可连接。适配器探测异常或超时会单独标记为离线。Android 禁用未知协议、未知状态及缺少基础能力的条目。
- 服务端在每次请求时核对授权。适配器还应在执行写操作时重新检查设备权限、引擎状态和会话条件。

## agent-v1

历史数据结构沿用现有 app-server 风格的 JSON-RPC，会话提供原始 ID、标题、项目分组字段、状态和时间戳。适配器将上游协议转换为下列方法。可直接参考 [历史映射](../server/src/adapter.ts)、[安卓协议客户端](../android/app/src/main/java/com/tapmyagent/android/data/remote/AppServerApi.kt) 和 [回环驱动](../tests/integration/Driver.kt)。

| 能力 | 适配器契约 |
| --- | --- |
| `thread.list` | 基础能力。实现 `thread/list`、`thread/loaded/list`、`thread/read`、`thread/resume`、`thread/turns/list`、`thread/items/list`、`thread/unsubscribe`。列表返回 data 和 nextCursor。只读快照将 canAcceptDirectInput 设为 false |
| `project.list` | `project/list` 返回 projects、threads、desktopOnline、continuation。项目 path 对应会话 cwd。没有此能力时可使用会话列表 |
| `thread.watch` | 在 resume 时订阅并在 unsubscribe 或断开时释放。poll 返回变化的 peer、threadId 和 state，由网关发送 `thread/changed`。状态为 changed、missing 或 unavailable |
| `message.receipt` | 支持 `message/receipt` 核对之前的提交。断线或写入暂不可用时仍应允许核对 |
| `message.submit` | 与 receipt 配套使用。可写的 resume 结果应返回 inputRevision 和 canAcceptDirectInput。按 clientId 去重并保护会话版本。见[文本续聊契约](continuation.md) |
| `runtime.full` | 使用完整的 app-server 运行时，包括 turn/start、事件、反向审批请求、工具、队列和配置等。可通过 open 对接双向流。适配器应将握手结果规范化为 agent-v1 |
| `thread.create`、`model.select`、`account.read` | 运行时的新建任务、模型选择和账号信息功能，按实际能力分别声明。当前新建任务面板要求完整运行时 |

## 增加一个引擎

1. 在 server/src 下实现 [EngineAdapter](../server/src/engines.ts)，提供 id、name、allowed 和 describe。使用 rpc 适配普通请求，或使用 open 对接双向运行时。描述方法只探测状态，不能创建会话或发送消息。
2. 在 [builtins.ts](../server/src/builtins.ts) 的 registrations 中注册工厂和本机探测条件。配置了 engines 白名单的部署还需加入对应 ID。重启网关后已配对的客户端会重新发现目录。
3. 使用 `tapmyagent engines` 检查两种角色的目录。在 [隔离联调](../tests/integration/write-integration.ts) 中验证列表、恢复、权限和状态变化。示例中的第三引擎没有 Android 枚举或专属界面。
4. 若增加新的交互类型，需扩展客户端支持的能力。不要把未实现的功能声明为可用，也不要把上游任意地址交给 Android 携带设备 token 访问。
