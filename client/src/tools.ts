export const commands = ["goal", "review", "compact", "shell"] as const;
export type Tool = (typeof commands)[number];
export const labels = {
  goal: "/goal · 会话目标",
  review: "/review · 审查",
  compact: "/compact · 压缩上下文",
  shell: "! · 远程 Shell",
};
export function intent(draft: string) {
  const m = /^(?:!(.*)|\/(goal|review|compact)(?:\s+(.*))?)$/s.exec(draft);
  if (m)
    return {
      kind: (m[2] || "shell") as Tool,
      input: (m[1] ?? m[3] ?? "").trim(),
    };
}
export function insertPhrase(
  text: string,
  start: number,
  end: number,
  phrase: string,
) {
  return {
    text: text.slice(0, start) + phrase + text.slice(end),
    caret: start + phrase.length,
  };
}
export function phrases(raw: unknown, profile: string): string[] {
  if (raw === null) return [];
  const data = raw as { version: number; profile: string; items: string[] };
  if (
    !data ||
    data.version !== 1 ||
    data.profile !== profile ||
    !Array.isArray(data.items) ||
    data.items.length > 64 ||
    !data.items.every(
      (s) => typeof s === "string" && s.trim() && s.length <= 2000,
    )
  )
    throw Error("短语记录无效，未覆盖原数据");
  return data.items;
}
export type Goal = {
  objective: string;
  status: string;
  tokensUsed: number;
  tokenBudget?: number;
};
