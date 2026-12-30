import { afterAll, expect, mock, test } from "bun:test";
import { ref } from "vue";
import type { Pending } from "../src/useTurn";
import { decode } from "../src/timeline";

const invoke = mock(
  async (_command: string, _args?: unknown): Promise<unknown> => {
    throw Error("unexpected command");
  },
);
mock.module("@tauri-apps/api/core", () => ({ Channel: class {}, invoke }));
const { useTurn } = await import("../src/useTurn");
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
  const writer = useTurn(
    () => ({ engine: "codex", thread: target.value }),
    () => false,
    () => {},
    finish,
    revoke,
  );
  invoke.mockClear();
  return { ...writer, target, finish, revoke };
}

test("a double tap sends once, a missing acknowledgement only retries reads", async () => {
  const w = setup();
  const pending: Pending = {
    engine: "codex",
    thread: "a",
    text: "repeat",
    clientId: "id",
  };
  invoke
    .mockRejectedValueOnce({ kind: "transient" })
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
    "send_turn",
    "session_info",
    "send_turn",
  ]);
  expect(invoke.mock.calls[0][1]).toMatchObject({
    request: { engine: "codex", thread: "a", text: "repeat" },
  });
  expect(invoke.mock.calls[2][1]).toMatchObject({
    request: { engine: "codex", thread: "a", text: null },
  });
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
        {
          type: "userMessage",
          clientId: "client-" + id,
          content: [{ text: "repeat" }],
        },
      ],
    })),
  });
  expect(rows.map((row) => row.clientId)).toEqual(["client-1", "client-2"]);
});

test("AGY replaces snapshots and recovery cannot submit or overwrite Codex with the same thread ID", async () => {
  const engine = ref("agy");
  const finish = mock(async () => {});
  const w = useTurn(
    () => ({ engine: engine.value, thread: "same", revision: "v1" }),
    () => false,
    () => {},
    finish,
    () => {},
  );
  const pending: Pending = {
    engine: "agy",
    thread: "same",
    clientId: "client",
    text: "hi",
    turnId: "turn-4",
    revision: "v1",
  };
  const frame = globalThis.requestAnimationFrame;
  let render: FrameRequestCallback;
  globalThis.requestAnimationFrame = (fn) => {
    render = fn;
    return 1;
  };
  invoke.mockClear();
  invoke
    .mockImplementationOnce(async (_cmd, args) => {
      const events = (args as { events: { onmessage: (v: unknown) => void } })
        .events;
      for (const [text, partial] of [
        ["a", false],
        ["ab", false],
        ["", true],
      ]) {
        events.onmessage({
          type: "agy",
          turn: "turn-4",
          items: [{ id: "i", text }],
          partial,
          confirmed: false,
        });
        render(0);
      }
      throw { kind: "transient" };
    })
    .mockResolvedValueOnce({ pending })
    .mockResolvedValueOnce({
      turn: "turn-4",
      page: { data: [{ id: "turn-4", status: "completed" }] },
    });
  try {
    engine.value = "codex";
    w.draft.value = "other";
    engine.value = "agy";
    expect(w.draft.value).toBe("");
    w.draft.value = "hi";
    await w.send();
    expect(w.replies.value).toEqual([{ id: "i", text: "ab" }]);
    expect(invoke.mock.calls[0][1]).toMatchObject({
      request: { engine: "agy", thread: "same", revision: "v1", text: "hi" },
    });
    engine.value = "codex";
    expect(w.visible.value).toBe(false);
    await w.recover();
    expect(invoke.mock.calls[2][1]).toMatchObject({
      request: { engine: "agy", thread: "same", revision: null, text: null },
    });
    expect(w.draft.value).toBe("other");
    expect(finish).not.toHaveBeenCalled();
  } finally {
    globalThis.requestAnimationFrame = frame;
  }
});
