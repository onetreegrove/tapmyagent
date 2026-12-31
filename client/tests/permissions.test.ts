import { test, expect } from "bun:test";
import { ref } from "vue";
import { usePermissions, effectiveLabel, label } from "../src/permissions";
test("new defaults and remembered overrides never cross profiles or engines", () => {
  const target = ref({ profile: "one", engine: "codex", thread: "same" });
  const prefs = usePermissions(() => target.value);
  const permission = { mode: "project" as const };
  prefs.apply({ permission, remember: true, changeDefault: true }, false);
  expect(prefs.take(target.value)).toEqual(permission);
  expect(prefs.take(target.value)).toEqual(permission);
  target.value.profile = "two";
  expect(prefs.initial.value).toBeUndefined();
  expect(prefs.selected.value).toBeUndefined();
  target.value.profile = "one";
  target.value.engine = "agy";
  expect(prefs.take(target.value)).toBeUndefined();
  target.value.engine = "codex";
  prefs.apply({ remember: false, changeDefault: false }, false);
  expect(prefs.selected.value).toBeUndefined();
  expect(prefs.initial.value).toEqual(permission);
  prefs.apply({ remember: false, changeDefault: true }, true);
  expect(prefs.initial.value).toBeUndefined();
});
test("custom, unconfirmed and dangerous reports are not displayed as a requested preset", () => {
  const current = {
    sandbox: "dangerFullAccess",
    mode: null,
    roots: 0,
    network: null,
    profile: null,
    policy: null,
    reviewer: null,
  };
  expect(effectiveLabel(current)).toBe("不受限制");
  expect(effectiveLabel({ ...current, sandbox: "externalSandbox" })).toBe(
    "自定义",
  );
  expect(effectiveLabel(null)).toBe("尚未确认");
  expect(label(undefined, true)).toBe("服务器默认");
  expect(label()).toBe("跟随会话");
});
