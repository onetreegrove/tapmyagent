export type Msg = { user: boolean; text: string };
export type Thread = {
  id: string;
  name?: string;
  preview?: string;
  cwd?: string;
};
export type Engine = {
  id: string;
  name: string;
  status: string;
  protocol: string;
  capabilities: string[];
};
export const engines = ["Codex", "Antigravity"].map((name, i) => ({
  id: i ? "agy" : "codex",
  name,
  status: "online",
  protocol: "agent-v1",
  capabilities: ["thread.list", "activity.groups", "activity.snapshots"],
}));
export const examples = [
  [
    "codex",
    "断线后如何恢复会话？",
    "tapmyagent",
    "手机切换网络时，怎样避免同一条消息发送两次？",
    "发送前先保存请求标识和草稿。网络恢复后，先查询原请求的回执，再更新界面。\n\n如果网关已经确认收到，就用返回的会话记录替换本地的待发送消息。",
    "能给一个查询回执的例子吗？",
    '可以。对于声明了 message.receipt 能力的引擎，沿用发送时生成的 clientId。\n\n~~~json\n{\n  "id": 42,\n  "method": "message/receipt",\n  "params": { "threadId": "one", "clientId": "12345678-1234-4000-8000-123456789abc" }\n}\n~~~\n\n如果结果仍然未知，保留草稿并提示用户手动核对。',
  ],
  [
    "codex",
    "为网关补充回归测试",
    "tapmyagent",
    "要覆盖哪些断线场景？",
    "分别在提交前、提交后收到回执前、收到回执后断开。重连后检查会话 ID 和新增消息数量。",
  ],
  [
    "codex",
    "整理移动端导航",
    "mobile",
    "手机上如何切换项目？",
    "窄屏用抽屉显示会话，点选后返回正文。宽屏保留侧栏，方便来回比较。",
  ],
  [
    "codex",
    "检查构建产物",
    "mobile",
    "Mac 预览版打包后在哪里？",
    "client/src-tauri/target/debug/bundle/macos/TapMyAgent Preview.app",
  ],
  [
    "agy",
    "优化代码块的阅读体验",
    "design-system",
    "小屏幕怎么处理长代码？",
    "只让代码块内部横向滚动，正文保持自然换行。",
  ],
  [
    "agy",
    "调整深色模式配色",
    "design-system",
    "深色主题需要注意什么？",
    "优先检查正文对比度、编辑器选区和焦点边框。",
  ],
];
export function messages(turns: any[]): Msg[] {
  return [...turns].reverse().flatMap((t) =>
    (t.items ?? []).flatMap((item: any) => {
      const user = item.type === "userMessage";
      const text = user
        ? item.content
            ?.map((c: any) => c.text)
            .filter(Boolean)
            .join("\n")
        : item.type === "agentMessage"
          ? item.text
          : null;
      return typeof text === "string" && text ? [{ user, text }] : [];
    }),
  );
}
