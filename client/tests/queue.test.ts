import { test, expect } from "bun:test";
import { ref, reactive } from "vue";
import { queueKey, useQueue, type QueueMemory, type Entry } from "../src/queue";
import type { invoke } from "@tauri-apps/api/core";
const row = { id: "s", clientId: "client", text: "hello" };
function setup() {
  const draft = ref("hello");
  const memory = reactive<QueueMemory>({ count: 0 });
  const calls: Record<string, string>[] = [];
  const responses: unknown[] = [];
  const revoked: string[] = [];
  const request = (async (cmd: string, { profile, thread, action }: any) => {
    expect([cmd, profile, thread]).toEqual(["thread_queue", "p", "t"]);
    calls.push(action);
    const response = responses.shift();
    if (typeof response === "function") return response();
    return response;
  }) as typeof invoke;
  const q = useQueue("p", "t", memory, draft, (m) => revoked.push(m), request);
  const page = (entries: Entry[] = [], active = "run") => ({ entries, active });
  return { q, page, memory, draft, calls, responses, revoked };
}
const fail = (kind: string) => () => {
  throw { kind, message: kind };
};
test("newest sync gates actions across disconnects and revocation", async () => {
  const { q, page, responses, revoked } = setup();
  expect(queueKey("p", "1")).not.toBe(queueKey("p2", "1"));
  responses.push(page([row]), page([], ""), fail("revoked"));
  const old = q.sync();
  q.invalidate();
  await q.sync();
  await old;
  expect(q.entries.value).toEqual([]);
  expect(q.valid.value).toBe(false);
  await q.sync();
  expect(revoked).toEqual(["revoked"]);
  expect(q.available.value).toBe(false);
});
test("single add checks exact client ID when acknowledgement is lost", async () => {
  const { q, page, memory, draft, calls, responses } = setup();
  responses.push(page(), fail("unknown"), page([row]));
  await q.sync();
  await Promise.all([q.add(), q.add()]);
  expect(calls.map((a) => a.kind)).toEqual(["sync", "add", "sync"]);
  expect(calls[2].check).toBe(calls[1].clientId);
  expect(memory.unknown?.text).toBe("hello");
  draft.value = "new";
  expect(q.valid.value).toBe(false);
  responses.push(
    page([{ ...row, clientId: calls[1].clientId }]),
    { ...page(), state: "running" },
    { ...page(), state: "ended" },
  );
  await q.sync();
  expect(memory.unknown).toBeUndefined();
  await q.sync();
  expect(q.notice.value).toContain("执行中");
  await q.sync();
  expect(q.notice.value).toContain("已结束");
  expect(draft.value).toBe("new");
  expect(calls.filter((a) => a.kind === "add")).toHaveLength(1);
});
test("never overwrite a draft or restore before a confirmed withdrawal", async () => {
  const { q, page, draft, calls, responses } = setup();
  responses.push(
    page([row, { ...row, id: "other", text: null }]),
    fail("unknown"),
    page([]),
  );
  await q.sync();
  await q.withdraw(q.entries.value[0], true);
  draft.value = "";
  await q.withdraw(q.entries.value[1], true);
  expect(calls).toHaveLength(1);
  await q.withdraw(q.entries.value[0], true);
  expect(draft.value).toBe("");
  expect(q.available.value).toBe(false);
});
test("confirmed move restores plain text and rejects stale row clicks", async () => {
  const { q, page, draft, calls, responses } = setup();
  responses.push(page([row]), null, page());
  await q.sync();
  draft.value = "";
  const old = q.entries.value[0];
  await q.withdraw(old, true);
  await q.withdraw(old, true);
  expect(draft.value).toBe(row.text!);
  expect(calls.map((a) => a.kind)).toEqual(["sync", "delete", "sync"]);
});
