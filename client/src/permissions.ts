import { computed, reactive } from "vue";

export const modes = {
  readOnly: ["只读", "可读文件，禁止写入和提权。"],
  manual: ["手动审批", "可在项目沙箱内读写，额外权限由你审批。"],
  auto: ["自动审批", "由自动审查器决定是否授予额外权限。"],
  project: ["项目内免审批", "可在项目沙箱内读写，超出权限的操作会被拒绝。"],
  full: ["完全放行", "关闭沙箱和审批，可访问主机账户可用的文件和网络。"],
} as const;
export type Mode = keyof typeof modes;
export type Permission = { mode: Mode; confirmFull?: boolean };
export type Choice = {
  permission?: Permission;
  remember: boolean;
  changeDefault: boolean;
};
export type Effective = {
  mode: Mode | null;
  sandbox: string;
  reviewer: string | null;
  policy: string | null;
  roots: number;
  network: boolean | null;
  profile: string | null;
};
export const label = (permission?: Permission, creating = false) =>
  permission ? modes[permission.mode][0] : creating ? "服务器默认" : "跟随会话";
export const effectiveLabel = (current?: Effective | null) =>
  current?.mode
    ? modes[current.mode][0]
    : current?.sandbox === "dangerFullAccess"
      ? "不受限制"
      : current
        ? "自定义"
        : "尚未确认";
export function permissionDetails(current: Effective) {
  const names: Record<string, string> = {
    workspaceWrite: "项目沙箱",
    readOnly: "只读沙箱",
    dangerFullAccess: "无沙箱",
    externalSandbox: "外部沙箱",
    "on-request": "按需审批",
    never: "不申请审批",
    untrusted: "非受信命令需审批",
    user: "由你审批",
    auto_review: "自动审查",
  };
  const describe = (s: string) => (Object.hasOwn(names, s) ? names[s] : s);
  return [
    describe(current.sandbox),
    current.policy ? describe(current.policy) : "自定义审批",
    current.policy === "never"
      ? ""
      : current.reviewer
        ? describe(current.reviewer)
        : "审批人未知",
  ]
    .filter(Boolean)
    .join(" · ");
}
type Scope = { profile: string; engine: string; thread: string };
const id = (t: Scope) => JSON.stringify([t.profile, t.engine, t.thread]);

// Local intent and server reports are independent. Neither is part of the
// delivery journal: recovering a turn must never submit another override.
export function usePermissions(target: () => Scope) {
  const pending = reactive(
    new Map<string, { value: Permission; remember: boolean }>(),
  );
  const defaults = reactive(new Map<string, Permission>());
  const reports = reactive(new Map<string, Effective>());
  const selected = computed(() => pending.get(id(target())));
  const current = computed(() => reports.get(id(target())));
  const initial = computed(() => defaults.get(target().profile));
  function apply(choice: Choice, creating: boolean) {
    const scope = target();
    if (scope.engine !== "codex") return;
    if (choice.changeDefault) {
      if (choice.permission) defaults.set(scope.profile, choice.permission);
      else defaults.delete(scope.profile);
    }
    if (creating) return;
    if (choice.permission)
      pending.set(id(scope), {
        value: choice.permission,
        remember: choice.remember,
      });
    else pending.delete(id(scope));
  }
  function report(scope: Scope, value?: Effective | null) {
    if (scope.engine !== "codex" || !scope.thread) return;
    if (value) reports.set(id(scope), value);
    else reports.delete(id(scope));
  }
  function take(scope: Scope) {
    const choice = pending.get(id(scope));
    if (!choice?.remember) pending.delete(id(scope));
    return choice?.value;
  }
  function restore(scope: Scope, value: Permission) {
    if (!pending.has(id(scope)))
      pending.set(id(scope), { value, remember: false });
  }
  function clear(forget: boolean) {
    reports.clear();
    if (forget) {
      const profile = target().profile;
      defaults.delete(profile);
      for (const key of pending.keys())
        if (JSON.parse(key)[0] === profile) pending.delete(key);
    }
  }
  return { selected, current, initial, report, apply, take, restore, clear };
}
