import { test, expect } from "bun:test";
import { reactive } from "vue";
import {
  collect,
  restoreDrafts,
  useLocal,
  cachePage,
  type Copy,
} from "../src/local";
import { queueKey, type QueueMemory } from "../src/queue";
import type { invoke } from "@tauri-apps/api/core";
function editors() {
  return reactive({
    drafts: new Map<string, string>(),
    selections: new Map<string, { model: string; effort?: string }>(),
  });
}
const page = {
  rows: [{ id: "turn", messages: [{ key: "k", user: true, text: "QA" }] }],
  inputRevision: "secret",
};
test("drafts scope same IDs across pairings, engines and queue uncertainty", () => {
  const maps = editors(),
    queues = reactive(new Map<string, QueueMemory>());
  for (const p of ["p", "p2"])
    for (const engine of ["agy", "codex"])
      maps.drafts.set(p + ":" + engine + ":thread:1", p + engine);
  maps.selections.set("p:codex:thread:1", { model: "a", effort: "low" });
  queues.set(queueKey("p", "thread:1"), {
    unknown: { kind: "add", turn: "t", text: "pending", clientId: "c" },
    count: 2,
  });
  const rows = collect("p", maps, queues);
  const restored = editors();
  queues.clear();
  restoreDrafts("p", rows, restored, queues);
  expect(restored.drafts.size).toBe(2);
  expect(restored.drafts.get("p:agy:thread:1")).toBe("pagy");
  expect(restored.selections.get("p:codex:thread:1")?.effort).toBe("low");
  expect(queues.get(queueKey("p", "thread:1"))?.unknown?.text).toBe("pending");
  expect(queues.has(queueKey("p2", "thread:1"))).toBe(false);
});
test("offline copies are bounded, text-only and never replace complete history with partial data", () => {
  let copies: Copy[] = [];
  for (let i = 0; i < 25; i++)
    copies = cachePage(copies, "agy", "" + i, "name", page, i);
  expect(copies).toHaveLength(20);
  expect(copies[0].time).toBe(24);
  expect(JSON.stringify(copies)).not.toContain("secret");
  expect(
    cachePage(copies, "agy", "24", "new", { ...page, historyPartial: true }),
  ).toBe(copies);
  for (let i = 0; i < 20; i++)
    copies = cachePage(copies, "codex", "" + i, "name", {
      rows: [
        {
          id: "t",
          messages: [{ key: "a", user: false, text: "长".repeat(31000) }],
        },
      ],
    });
  expect(new TextEncoder().encode(JSON.stringify(copies)).length).toBeLessThan(
    1024 * 1024,
  );
  expect(copies[0].thread).toBe("19");
});
test("encryption opt-in, disable, revocation, and unknown versions fail independently", async () => {
  const maps = editors(),
    queues = reactive(new Map<string, QueueMemory>());
  const store = new Map<string, any>();
  const request = (async (
    _cmd: string,
    { profile, kind, write, value }: any,
  ) => {
    const key = profile + kind;
    if (!write) return store.get(key);
    if (value) store.set(key, JSON.parse(JSON.stringify(value)));
    else store.delete(key);
  }) as typeof invoke;
  const l = useLocal(maps, queues, request);
  await l.load("p");
  maps.drafts.set("p:agy:a", "test");
  await l.flush();
  expect(store.size).toBe(0);
  await l.toggle("drafts", true);
  await l.toggle("reading", true);
  l.remember("agy", "a", "A", page);
  maps.drafts.set("p:agy:a", "new");
  await l.flush();
  expect(store.get("pdrafts").items[0].text).toBe("new");
  await l.toggle("drafts", false);
  expect(store.has("pdrafts")).toBe(false);
  store.set("pdrafts", { version: 2, profile: "p", items: [] });
  await l.load("p");
  expect(l.problems.value.drafts).toContain("不兼容");
  expect(l.copies.value).toHaveLength(1);
  l.revoke();
  await l.flush();
  expect(store.size).toBe(0);
  expect(l.copies.value).toHaveLength(0);
});
