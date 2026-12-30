import { afterAll, expect, mock, test } from "bun:test";
import { ref } from "vue";
import type { Pending } from "../src/useCodex";
import { decode } from "../src/timeline";

const invoke = mock(async (_command: string, _args?: unknown): Promise<unknown> => {
  throw Error("unexpected command");
});
mock.module("@tauri-apps/api/core", () => ({ Channel: class {}, invoke }));
const { useCodex } = await import("../src/useCodex");
const cancel = globalThis.cancelAnimationFrame;
globalThis.cancelAnimationFrame = () => {};
afterAll(() => {
  globalThis.cancelAnimationFrame = cancel;
  mock.restore();
});

function setup() {
  const target = ref("a");
  const finish = mock(async () => {});
  const revoke = mock((_message: string) => {});
  const writer = useCodex(() => target.value, () => false, () => {}, finish, revoke);
  invoke.mockClear();
  return { ...writer, target, finish, revoke };
}

test("a double tap sends once, a missing acknowledgement only retries reads", async () => {
  const w = setup();
  const pending: Pending = { thread: "a", text: "repeat", clientId: "id" };
  invoke.mockRejectedValueOnce({ kind: "transient" })
    .mockResolvedValueOnce({ pending })
    .mockResolvedValueOnce({
      turn: "t",
      page: { data: [{ id: "t", status: "completed" }] },
    });
  w.draft.value = "repeat";
  const sending = w.send();
  expect(w.send()).toBeUndefined();
  await sending;
  expect(w.status.value).toContain("不会自动重发");
  expect(w.send()).toBeUndefined();
  w.target.value = "b";
  w.draft.value = "other";
  expect(w.visible.value).toBe(false);
  await w.recover();
  expect(invoke.mock.calls.map(([name]) => name)).toEqual([
    "codex_turn", "session_info", "codex_turn",
  ]);
  expect(invoke.mock.calls[0][1]).toMatchObject({ thread: "a", text: "repeat" });
  expect(invoke.mock.calls[2][1]).toMatchObject({ thread: "a", text: null });
  expect(w.finish).not.toHaveBeenCalled();
  expect(w.operation.value).toBeUndefined();
  expect(w.draft.value).toBe("other");
});

test("preflight errors restore only the original draft and revocation is visible", async () => {
  const w = setup();
  w.draft.value = "hello";
  invoke.mockRejectedValueOnce({ message: "busy" }).mockResolvedValueOnce({});
  await w.send();
  expect(w.draft.value).toBe("hello");
  expect(w.feedback.value).toBe("busy");
  w.target.value = "b";
  expect(w.feedback.value).toBe("");
  expect(w.draft.value).toBe("");
  w.target.value = "a";
  invoke.mockRejectedValueOnce({ kind: "revoked", message: "expired" });
  await w.send();
  expect(w.revoke).toHaveBeenCalledWith("expired");
});

test("history keeps the user message identity even when text repeats", () => {
  const { rows } = decode({
    data: ["2", "1"].map((id) => ({
      id,
      items: [
        { type: "agentMessage", clientId: "ignore", text: "response" },
        { type: "userMessage", clientId: "client-" + id, content: [{ text: "repeat" }] },
      ],
    })),
  });
  expect(rows.map((row) => row.clientId)).toEqual(["client-1", "client-2"]);
});
