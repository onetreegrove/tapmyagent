export type Account = {
  type: string;
  email?: string;
  plan?: string;
  workspace?: string;
  userId?: string;
};
export type Usage = {
  days: { date: string; tokens: number }[];
  partial: boolean;
  total?: number;
};
export type Quota = {
  updated?: number;
  groups: {
    name: string;
    windows: { used: number; minutes?: number; reset?: number }[];
    balance?: string;
    unlimited: boolean;
    remaining?: number;
  }[];
  resets?: number;
  history?: Usage;
};
export const windowName = (n?: number) =>
  n === 300 ? "5 小时" : n === 10080 ? "每周" : n ? n + " 分钟" : "未指定窗口";
export const dateTime = (s?: number) =>
  s && Number.isFinite(new Date(s * 1000).getTime())
    ? new Date(s * 1000).toLocaleString()
    : "时间未知";
export function accountName(a: Account | null) {
  return a
    ? [a.email || a.type, a.workspace, a.plan].filter(Boolean).join(" · ")
    : "未登录";
}
