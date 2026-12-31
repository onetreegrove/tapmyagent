import type { Timeline } from "./timeline";

export type ForkPoint = {
  id: string;
  label: string;
  position: string;
  message?: string;
  attachments: number;
};

export function forkPoints(timeline: Timeline, active?: string): ForkPoint[] {
  return timeline.rows
    .flatMap((row, index) => {
      if (
        !row.id ||
        row.id === "pending" ||
        row.id === active ||
        !["completed", "interrupted", "failed"].includes(row.status ?? "")
      )
        return [];
      const input = row.messages.find((m) => m.user && m.text.trim());
      const attachments = row.attachments ?? 0;
      const text = input?.text ?? row.messages.find((m) => !m.user)?.text;
      return [
        {
          id: row.id,
          position: timeline.cursor
            ? "倒数第 " + (timeline.rows.length - index) + " 轮"
            : "第 " + (index + 1) + " 轮",
          label:
            text?.trim().replace(/\s+/g, " ").slice(0, 120) ||
            (attachments ? "附件消息" : "未记录文字"),
          message: input?.key,
          attachments,
        },
      ];
    })
    .reverse();
}

export function branchPosition(point: ForkPoint, latest: boolean) {
  const scope = latest ? "完整会话" : "截至" + point.position;
  return scope + " · " + point.label;
}
