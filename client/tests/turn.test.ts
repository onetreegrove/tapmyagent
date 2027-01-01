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
    () => ({ profile: "first", engine: "codex", thread: target.value }),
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
  const pending: Omit<Pending, "profile"> = {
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
    () => ({
      profile: "first",
      engine: engine.value,
      thread: "same",
      revision: "v1",
    }),
    () => false,
    () => {},
    finish,
    () => {},
  );
  const pending: Omit<Pending, "profile"> = {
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
    w.selection.value = { model: "codex-only" };
    engine.value = "agy";
    expect(w.selection.value).toBeUndefined();
    w.selection.value = { model: "flash" };
    expect(w.draft.value).toBe("");
    w.draft.value = "hi";
    await w.send();
    expect(w.replies.value).toEqual([{ id: "i", text: "ab" }]);
    expect(invoke.mock.calls[0][1]).toMatchObject({
      request: {
        engine: "agy",
        thread: "same",
        revision: "v1",
        text: "hi",
        selection: { model: "flash" },
      },
    });
    engine.value = "codex";
    expect(w.visible.value).toBe(false);
    await w.recover();
    expect(invoke.mock.calls[2][1]).toMatchObject({
      request: { engine: "agy", thread: "same", revision: null, text: null },
    });
    expect(w.selection.value?.model).toBe("codex-only");
    expect(w.draft.value).toBe("other");
    expect(finish).not.toHaveBeenCalled();
  } finally {
    globalThis.requestAnimationFrame = frame;
  }
});

test("desktop observation, resolution and reconnect never reapply an old answer", async () => {
  const w = setup();
  w.draft.value = "unsent";
  let resolve!: (v: unknown) => void;
  let dispatch!: (v: unknown) => void;
  const frame = globalThis.requestAnimationFrame;
  globalThis.requestAnimationFrame = () => 1;
  try {
    invoke.mockImplementationOnce(async (_, args) => {
      dispatch = (args as { events: { onmessage: (v: unknown) => void } })
        .events.onmessage;
      return new Promise((done) => {
        resolve = done;
      });
    });
    const follow = w.observe("turn");
    expect(invoke.mock.calls[0][1]).toMatchObject({
      request: { engine: "codex", thread: "a", text: null, observe: "turn" },
    });
    const ask = (key: string, turn = "turn") =>
      dispatch({
        type: "prompt",
        key,
        turn,
        card: { kind: "command", choices: ["accept"] },
      });
    ask("other", "wrong");
    expect(w.prompts.value).toHaveLength(0);
    ask("first");
    ask("second");
    const first = w.prompts.value[0];
    dispatch({ type: "resolved", keys: ["first"] });
    await w.answer(first, "accept", []);
    const second = w.prompts.value[0];
    w.target.value = "b";
    await w.answer(second, "accept", []);
    w.target.value = "a";
    dispatch({ type: "reconnecting", delay: 1 });
    expect(w.prompts.value).toHaveLength(0);
    ask("fresh");
    await w.answer(second, "accept", []);
    expect(invoke.mock.calls).toHaveLength(1);
    const fresh = w.prompts.value[0];
    invoke.mockResolvedValueOnce(undefined);
    await Promise.all([
      w.answer(fresh, "accept", []),
      w.answer(fresh, "accept", []),
    ]);
    expect(invoke.mock.calls[1]).toEqual([
      "answer_codex",
      {
        profile: "first",
        answer: {
          key: "fresh",
          thread: "a",
          turn: "turn",
          decision: "accept",
          answers: [],
        },
      },
    ]);
    expect(invoke.mock.calls).toHaveLength(2);
    dispatch({ type: "steer", key: "live", turn: "turn" });
    resolve({
      turn: "turn",
      page: { data: [{ id: "turn", status: "completed" }] },
    });
    await follow;
    expect(w.supplement.value).toBeUndefined();
    expect(w.draft.value).toBe("unsent");
    expect(w.operation.value).toBeUndefined();
  } finally {
    globalThis.requestAnimationFrame = frame;
  }
});

test("AGY control is single-use, scoped to the visible task and independent of delivery", async () => {
  const target = ref("a");
  const w = useTurn(
    () => ({ profile: "first", engine: "agy", thread: target.value }),
    () => false,
    () => {},
    async () => {},
    () => {},
  );
  let resolve!: (v: unknown) => void;
  let dispatch!: (v: unknown) => void;
  const frame = globalThis.requestAnimationFrame;
  globalThis.requestAnimationFrame = () => 1;
  invoke.mockClear();
  try {
    invoke.mockImplementationOnce(async (_, args) => {
      dispatch = (args as { events: { onmessage: (v: unknown) => void } })
        .events.onmessage;
      return new Promise((done) => {
        resolve = done;
      });
    });
    const follow = w.observe("turn-2");
    const live = (ticket: string) =>
      dispatch({
        type: "agy",
        turn: "turn-2",
        ticket,
        items: [],
        confirmed: true,
        waiting: false,
        partial: false,
      });
    live("old");
    target.value = "b";
    await w.control("old", "stop");
    expect(w.activeTicket.value).toBeUndefined();
    target.value = "a";
    dispatch({ type: "reconnecting", delay: 1 });
    await w.control("old", "stop");
    live("new");
    await w.control("old", "steer", "ab");
    expect(invoke).toHaveBeenCalledTimes(1);
    invoke.mockResolvedValueOnce("已转交");
    const sent = w.control("new", "steer", "ab");
    await w.control("new", "stop");
    await sent;
    expect(invoke.mock.calls[1]).toEqual([
      "control_agy",
      {
        profile: "first",
        control: {
          thread: "a",
          turn: "turn-2",
          key: "new",
          action: "steer",
          text: "ab",
        },
      },
    ]);
    expect(w.controlNote.value).toBe("已转交");
    expect(w.running.value).toBe(true);
    live("third");
    invoke.mockResolvedValueOnce("等待 AGY 结束");
    await w.control("third", "stop");
    expect(w.feedback.value).toBe("");
    resolve({
      turn: "turn-2",
      page: {
        stoppedByHook: true,
        data: [{ id: "turn-2", status: "completed" }],
      },
    });
    await follow;
    expect(w.feedback.value).toBe("AGY 本轮已停止");
    expect(w.activeTicket.value).toBeUndefined();
    expect(invoke.mock.calls.map(([method]) => method)).toEqual([
      "send_turn",
      "control_agy",
      "control_agy",
    ]);
  } finally {
    globalThis.requestAnimationFrame = frame;
  }
});

test("task list separates identical engine-local IDs and prioritizes live requests over flags", async () => {
  const { mergeTasks, attention } = await import("../src/useTasks");
  const thread = {
    id: "same",
    status: { type: "active", activeFlags: ["waitingOnUserInput"] },
  };
  const pending = {
    profile: "first",
    engine: "codex",
    thread: "same",
    turnId: "t",
    clientId: "",
    text: "",
    observing: true,
  };
  const sources = [
    { engine: "agy", data: [thread] },
    { engine: "codex", data: [thread] },
  ];
  const flags = mergeTasks(sources, [], new Map());
  expect(flags.filter(attention).map((t) => t.engine)).toEqual(["codex"]);
  const combined = mergeTasks(
    sources,
    [
      {
        op: pending,
        running: true,
        prompts: [
          {
            key: "prompt",
            turn: "t",
            card: { kind: "command", choices: ["accept"] },
          },
        ],
      },
      {
        op: {
          ...pending,
          observing: false,
          thread: "older",
          clientId: "saved",
        },
        running: false,
        prompts: [],
      },
    ],
    new Map([
      ["codex:older", { id: "older", name: "previous", status: thread.status }],
    ]),
  );
  expect(combined).toHaveLength(3);
  expect(combined[0]).toMatchObject({
    engine: "codex",
    input: false,
    approval: true,
    attached: true,
    requests: 1,
  });
  expect(combined[1]).toMatchObject({
    check: true,
    thread: { name: "previous" },
    input: false,
  });
  expect(combined[2].engine).toBe("agy");
});

test("parallel observations keep mixed questions and answers scoped to the selected thread", async () => {
  const { useTracks } = await import("../src/useTracks");
  const thread = ref("a");
  const finish = mock(async () => {});
  const w = useTracks(
    () => ({ profile: "first", engine: "codex", thread: thread.value }),
    () => false,
    () => {},
    finish,
    () => {},
  );
  const channels = new Map<string, (msg: unknown) => void>();
  const done = new Map<string, (value: unknown) => void>();
  const open = async (_: string, args: unknown) => {
    const { request, events } = args as {
      request: { thread: string };
      events: { onmessage: (msg: unknown) => void };
    };
    channels.set(request.thread, events.onmessage);
    return new Promise((resolve) => done.set(request.thread, resolve));
  };
  invoke.mockClear();
  invoke.mockImplementationOnce(open).mockImplementationOnce(open);
  const a = w.observe("t");
  const ask = (id: string, k: string, kind: string) =>
    channels.get(id)!({
      type: "prompt",
      key: k,
      turn: "t",
      card: { kind, choices: [] },
    });
  ask("a", "first", "command");
  ask("a", "second", "input");
  const old = w.prompts.value[0];
  thread.value = "b";
  const b = w.observe("t");
  await w.observe("t");
  ask("b", "other", "command");
  expect(w.tracking.value).toHaveLength(2);
  expect(w.prompts.value.map((p) => p.key)).toEqual(["other"]);
  await w.answer(old, "accept", []);
  expect(invoke.mock.calls).toHaveLength(2);
  thread.value = "a";
  w.prioritize("second");
  expect(w.prompts.value[0].card.kind).toBe("input");
  invoke.mockResolvedValueOnce(undefined);
  await w.answer(w.prompts.value[0], "answer", ["ok"]);
  expect(invoke.mock.calls[2][1]).toMatchObject({
    answer: { key: "second", thread: "a", answers: ["ok"] },
  });
  expect(w.prompts.value[0].key).toBe("first");
  channels.get("b")!({ type: "reconnecting", delay: 1 });
  expect(w.prompts.value[0].key).toBe("first");
  invoke.mockResolvedValueOnce(undefined);
  await w.pauseTask("codex:b");
  expect(invoke.mock.calls[3]).toEqual([
    "pause_turn",
    { profile: "first", engine: "codex", thread: "b" },
  ]);
  const completed = {
    turn: "t",
    page: { data: [{ id: "t", status: "completed" }] },
  };
  done.get("b")!(completed);
  await b;
  expect(finish).not.toHaveBeenCalled();
  expect(w.anyRunning.value).toBe(true);
  done.get("a")!(completed);
  await a;
  expect(finish).toHaveBeenCalledTimes(1);
  expect(w.tracking.value).toHaveLength(0);
  expect(w.anyRunning.value).toBe(false);
});

test("model selections follow each draft, survive preflight errors and stay out of recovery", async () => {
  const w = setup();
  const choice = { model: "slug", effort: "high" };
  w.selection.value = choice;
  w.draft.value = "hello";
  w.target.value = "b";
  expect(w.selection.value).toBeUndefined();
  w.selection.value = { model: "other" };
  w.target.value = "a";
  invoke
    .mockRejectedValueOnce({ message: "model changed" })
    .mockResolvedValueOnce({});
  await w.send();
  expect(w.selection.value).toEqual(choice);
  expect(w.draft.value).toBe("hello");
  expect(invoke.mock.calls[0][1]).toMatchObject({
    request: { selection: choice },
  });
  invoke
    .mockRejectedValueOnce({ kind: "transient" })
    .mockResolvedValueOnce({
      pending: {
        engine: "codex",
        thread: "a",
        text: "hello",
        clientId: "id",
        selection: choice,
      },
    })
    .mockResolvedValueOnce({
      turn: "t",
      page: { data: [{ id: "t", status: "completed" }] },
    });
  await w.send();
  expect(w.operation.value?.selection).toEqual(choice);
  await w.recover();
  expect(invoke.mock.calls[4][1]).not.toHaveProperty("request.selection");
  expect(w.selection.value).toBeUndefined();
  w.target.value = "b";
  expect(w.selection.value?.model).toBe("other");
  w.clearTurn();
  expect(w.selection.value).toBeUndefined();
});

test("identical engine/thread IDs never share drafts or model selections across pairings", async () => {
  const profile = ref("first");
  const w = useTurn(
    () => ({ engine: "codex", thread: "same", profile: profile.value }),
    () => false,
    () => {},
    async () => {},
    () => {},
  );
  w.draft.value = "first text";
  w.selection.value = { model: "first model" };
  w.clearTurn(true);
  profile.value = "second";
  expect(w.draft.value).toBe("");
  expect(w.selection.value).toBeUndefined();
  w.draft.value = "second text";
  invoke.mockClear();
  invoke
    .mockRejectedValueOnce({ message: "offline" })
    .mockResolvedValueOnce({});
  await w.send();
  expect(invoke.mock.calls[0][1]).toMatchObject({
    request: { profile: "second", text: "second text" },
  });
  w.clearTurn();
  expect(w.draft.value).toBe("");
  profile.value = "first";
  expect(w.draft.value).toBe("first text");
  expect(w.selection.value?.model).toBe("first model");
});

test("a delayed dismissal cannot clear the next gateway's receipt", async () => {
  const profile = ref("A");
  const target = () => ({
    profile: profile.value,
    engine: "codex",
    thread: "same",
  });
  const w = useTurn(
    target,
    () => false,
    () => {},
    async () => {},
    () => {},
  );
  const receipt = () => ({ ...target(), clientId: "id", text: "same" });
  w.operation.value = receipt();
  let complete!: () => void;
  invoke.mockClear();
  invoke.mockImplementationOnce(
    () =>
      new Promise<void>((resolve) => {
        complete = resolve;
      }),
  );
  const dismissing = w.dismiss();
  expect(invoke.mock.calls[0]).toEqual([
    "dismiss_turn",
    { profile: "A", clientId: "id" },
  ]);
  w.clearTurn(true);
  profile.value = "B";
  w.operation.value = receipt();
  complete();
  await dismissing;
  expect(w.operation.value).toEqual(receipt());
});

test("late replies and notices are scoped to their original pairing", async () => {
  const profile = ref("A");
  const finish = mock(async () => {});
  const w = useTurn(
    () => ({ profile: profile.value, engine: "codex", thread: "same" }),
    () => false,
    () => {},
    finish,
    () => {},
  );
  invoke.mockResolvedValueOnce({
    turn: "t",
    page: { data: [{ id: "t", status: "interrupted" }] },
  });
  const observing = w.observe("t");
  profile.value = "B";
  expect(w.visible.value).toBe(false);
  await observing;
  expect(finish).not.toHaveBeenCalled();
  expect(w.feedback.value).toBe("");
  profile.value = "A";
  expect(w.feedback.value).toBe("本轮已中断");
});

test("Codex interrupt is single-use, scoped, and awaits the terminal snapshot", async () => {
  const w = setup();
  let resolve!: (v: unknown) => void;
  let dispatch!: (v: unknown) => void;
  invoke.mockImplementationOnce(async (_, args) => {
    dispatch = (args as { events: { onmessage: (v: unknown) => void } }).events
      .onmessage;
    return new Promise((done) => {
      resolve = done;
    });
  });
  const follow = w.observe("turn");
  dispatch({ type: "steer", key: "old", turn: "turn" });
  const old = w.supplement.value!;
  dispatch({ type: "reconnecting", delay: 1 });
  dispatch({ type: "steer", key: "current", turn: "turn" });
  const current = w.supplement.value!;
  await w.answer(old, "interrupt", []);
  w.target.value = "b";
  await w.answer(current, "interrupt", []);
  w.target.value = "a";
  expect(invoke.mock.calls).toHaveLength(1);
  invoke.mockResolvedValueOnce(undefined);
  await Promise.all([
    w.answer(current, "interrupt", []),
    w.answer(current, "interrupt", []),
  ]);
  expect(invoke.mock.calls[1]).toEqual([
    "answer_codex",
    {
      profile: "first",
      answer: {
        thread: "a",
        turn: "turn",
        key: "current",
        decision: "interrupt",
        answers: [],
      },
    },
  ]);
  expect(w.running.value).toBe(true);
  expect(w.controlNote.value).toContain("等待 Codex");
  expect(w.supplement.value).toBeUndefined();
  await w.answer(current, "interrupt", []);
  expect(invoke.mock.calls).toHaveLength(2);
  resolve({
    turn: "turn",
    page: { data: [{ id: "turn", status: "interrupted" }] },
  });
  await follow;
  expect(w.feedback.value).toBe("本轮已中断");
});

test("lost interrupt response never replays or mislabels a completed turn", async () => {
  const w = setup();
  let resolve!: (v: unknown) => void;
  let dispatch!: (v: unknown) => void;
  invoke.mockImplementationOnce(async (_, args) => {
    dispatch = (args as { events: { onmessage: (v: unknown) => void } }).events
      .onmessage;
    return new Promise((done) => {
      resolve = done;
    });
  });
  const follow = w.observe("turn");
  dispatch({ type: "steer", key: "lost", turn: "turn" });
  const old = w.supplement.value!;
  invoke.mockRejectedValueOnce("结果待核对");
  await w.answer(old, "interrupt", []);
  expect(w.controlNote.value).toContain("待核对");
  dispatch({ type: "reconnecting", delay: 1 });
  dispatch({ type: "steer", key: "new", turn: "turn" });
  await w.answer(old, "interrupt", []);
  resolve({
    turn: "turn",
    page: { data: [{ id: "turn", status: "completed" }] },
  });
  await follow;
  expect(invoke.mock.calls).toHaveLength(2);
  expect(w.feedback.value).not.toContain("已中断");
});

test("creating binds the first turn once, without consuming the previous draft", async () => {
  const w = setup();
  w.draft.value = "prior draft";
  const opened = mock((id: string) => {
    w.target.value = id;
  });
  const project = { cwd: "/work app", projectId: "p" };
  let resolve!: (v: unknown) => void;
  invoke.mockImplementationOnce(async (_, args) => {
    const { events } = args as { events: { onmessage: (v: unknown) => void } };
    events.onmessage({ type: "created", thread: "new" });
    events.onmessage({ type: "record", clientId: "once" });
    const frame = globalThis.requestAnimationFrame;
    globalThis.requestAnimationFrame = () => 1;
    try {
      events.onmessage({ type: "accepted", turn: "turn" });
    } finally {
      globalThis.requestAnimationFrame = frame;
    }
    return new Promise((done) => {
      resolve = done;
    });
  });
  const sent = w.createThread(project, " first ", opened);
  expect(w.visible.value).toBe(true);
  expect(w.operation.value).toMatchObject({
    thread: "new",
    clientId: "once",
    turnId: "turn",
    text: "first",
  });
  await expect(w.createThread(project, "first", opened)).rejects.toThrow();
  expect(invoke.mock.calls).toHaveLength(1);
  expect(invoke.mock.calls[0][1]).toMatchObject({
    request: {
      profile: "first",
      engine: "codex",
      create: project,
      thread: "",
      text: "first",
    },
  });
  resolve({
    created: "new",
    turn: "turn",
    page: { data: [{ id: "turn", status: "completed" }] },
  });
  await sent;
  expect(opened).toHaveBeenCalledTimes(1);
  expect(w.finish).toHaveBeenCalledTimes(1);
  expect(w.draft.value).toBe("");
  w.target.value = "a";
  expect(w.draft.value).toBe("prior draft");
});

test("ambiguous creation never retries or turns into a message for the old thread", async () => {
  const w = setup();
  const opened = mock(() => {});
  const error = { kind: "creationUnknown", message: "check first" };
  invoke.mockRejectedValueOnce(error);
  await expect(
    w.createThread({ cwd: "/work" }, "hello", opened),
  ).rejects.toEqual(error);
  await w.recover();
  expect(opened).not.toHaveBeenCalled();
  expect(w.operation.value).toBeUndefined();
  expect(w.running.value).toBe(false);
  expect(invoke.mock.calls).toHaveLength(1);
});

test("a lost first-turn acknowledgement only reconciles the new thread", async () => {
  const w = setup();
  const opened = mock((id: string) => {
    w.target.value = id;
  });
  invoke
    .mockRejectedValueOnce({ created: "new", kind: "transient" })
    .mockResolvedValueOnce({
      pending: {
        engine: "codex",
        thread: "new",
        clientId: "id",
        text: "first",
      },
    })
    .mockResolvedValueOnce({
      turn: "t",
      page: { data: [{ id: "t", status: "completed" }] },
    });
  await w.createThread({ cwd: "/work" }, "first", opened);
  expect(w.operation.value?.thread).toBe("new");
  await w.recover();
  expect(invoke.mock.calls.map(([cmd]) => cmd)).toEqual([
    "send_turn",
    "session_info",
    "send_turn",
  ]);
  const retry = invoke.mock.calls[2][1] as { request: unknown };
  expect(retry.request).toMatchObject({ thread: "new", text: null });
  expect(retry.request).not.toHaveProperty("create");
  expect(opened).toHaveBeenCalledTimes(1);
});

test("a rejected first message stays as a draft in the newly created thread", async () => {
  const w = setup();
  invoke
    .mockRejectedValueOnce({ created: "new", message: "rejected" })
    .mockResolvedValueOnce({});
  await w.createThread({ cwd: "/work" }, "first", (id) => {
    w.target.value = id;
  });
  expect(w.operation.value).toBeUndefined();
  expect(w.feedback.value).toBe("rejected");
  expect(w.draft.value).toBe("first");
  expect(invoke.mock.calls).toHaveLength(2);
});

test("permission intent is scoped to a pairing, thread and fresh submission", async () => {
  const w = setup();
  const manual = { mode: "manual" as const };
  w.permissions.apply(
    { permission: manual, remember: false, changeDefault: true },
    false,
  );
  w.draft.value = "hello";
  invoke
    .mockRejectedValueOnce({ message: "offline" })
    .mockResolvedValueOnce({});
  await w.send();
  expect(w.permissions.selected.value?.value).toEqual(manual);
  expect(w.permissions.initial.value).toEqual(manual);
  const current = { mode: "readOnly", sandbox: "readOnly" };
  invoke.mockResolvedValueOnce({
    turn: "t",
    page: {
      data: [{ id: "t", status: "completed" }],
      effectivePermission: current,
    },
  });
  await w.send();
  expect(invoke.mock.calls[2][1]).toMatchObject({
    request: { permission: manual },
  });
  expect(w.permissions.selected.value).toBeUndefined();
  expect(w.permissions.current.value).toEqual(current);
  w.target.value = "other";
  expect(w.permissions.current.value).toBeUndefined();
  w.permissions.apply(
    { permission: manual, remember: true, changeDefault: false },
    false,
  );
  w.draft.value = "next";
  invoke
    .mockRejectedValueOnce({ message: "lost" })
    .mockResolvedValueOnce({
      pending: {
        engine: "codex",
        thread: "other",
        clientId: "once",
        text: "next",
      },
    })
    .mockResolvedValueOnce({
      turn: "t",
      page: { data: [{ id: "t", status: "completed" }] },
    });
  await w.send();
  await w.recover();
  expect(invoke.mock.calls.at(-1)?.[1]).not.toHaveProperty(
    "request.permission",
  );
  expect(w.permissions.selected.value?.remember).toBe(true);
  w.clearTurn();
  expect(w.permissions.initial.value).toBeUndefined();
  expect(w.permissions.selected.value).toBeUndefined();
});

test("a new thread with an unconfirmed permission keeps the message and preset for explicit review", async () => {
  const w = setup();
  const permission = { mode: "readOnly" as const };
  invoke
    .mockRejectedValueOnce({
      kind: "other",
      created: "new",
      message: "实际权限与选择不符",
    })
    .mockResolvedValueOnce({});
  await w.createThread({ cwd: "/work", permission }, "hello", (id) => {
    w.target.value = id;
  });
  expect(w.target.value).toBe("new");
  expect(w.draft.value).toBe("hello");
  expect(w.permissions.selected.value?.value).toEqual(permission);
  expect(w.permissions.current.value).toBeUndefined();
  expect(w.feedback.value).toContain("实际权限");
  expect(invoke.mock.calls.map(([name]) => name)).toEqual([
    "send_turn",
    "session_info",
  ]);
  expect(invoke.mock.calls[0][1]).toMatchObject({
    request: { create: { permission } },
  });
  expect(invoke.mock.calls[0][1]).not.toHaveProperty("request.permission");
  w.target.value = "a";
  expect(w.permissions.selected.value).toBeUndefined();
});

test("Codex media is scoped, editable after rejection and never repeated on recovery", async () => {
  const w = setup();
  const file = {
    type: "image" as const,
    name: "ok.png",
    url: "data:image/png;base64,iVBORw0KGgo=",
  };
  w.files.value = [file];
  w.target.value = "b";
  expect(w.files.value).toEqual([]);
  w.target.value = "a";
  invoke
    .mockRejectedValueOnce({ kind: "other", message: "rejected" })
    .mockResolvedValueOnce({});
  await w.send();
  expect(w.files.value).toEqual([file]);
  expect(invoke.mock.calls[0][1]).toMatchObject({
    request: { text: "", files: [{ type: "image", url: file.url }] },
  });
  invoke
    .mockRejectedValueOnce({ kind: "transient" })
    .mockResolvedValueOnce({
      pending: {
        engine: "codex",
        thread: "a",
        text: "",
        clientId: "id",
        attachmentCount: 1,
      },
    })
    .mockResolvedValueOnce({
      turn: "t",
      page: { data: [{ id: "t", status: "completed" }] },
    });
  await w.send();
  await w.recover();
  expect(w.files.value).toEqual([]);
  expect((invoke.mock.calls.at(-1)?.[1] as any).request.files).toBeUndefined();
});

test("foreground recovers only confirmed interrupted receipts and never resends", async () => {
  for (const kind of ["transient", "other"]) {
    const w = setup();
    const pending = { engine: "codex", thread: "a", text: "hello", clientId: "id" };
    invoke.mockRejectedValueOnce({ kind }).mockResolvedValueOnce({ pending });
    w.draft.value = "hello";
    await w.send();
    if (kind === "transient")
      invoke.mockResolvedValueOnce({
        turn: "t",
        page: { data: [{ id: "t", status: "completed" }] },
      });
    const first = w.resumeInterrupted();
    expect(w.resumeInterrupted()).toBeUndefined();
    await first;
    expect(invoke.mock.calls.length).toBe(kind === "transient" ? 3 : 2);
    if (kind === "transient")
      expect(invoke.mock.calls[2][1]).toMatchObject({
        request: { engine: "codex", thread: "a", text: null },
      });
    else expect(w.operation.value?.clientId).toBe("id");
  }
});

test("long streaming messages batch Markdown work without dropping deltas or final history", async () => {
  const w = setup();
  let paint: FrameRequestCallback;
  const original = globalThis.requestAnimationFrame;
  globalThis.requestAnimationFrame = (fn) => {
    paint = fn;
    return 1;
  };
  const long = "字".repeat(16000);
  const seen: string[] = [];
  invoke.mockImplementationOnce(async (_cmd, args) => {
    const { events } = args as { events: { onmessage: (v: unknown) => void } };
    for (const [time, text] of [
      [0, long],
      [16, "甲"],
      [32, "乙"],
      [128, "丙"],
      [144, "丁"],
    ] as const) {
      events.onmessage({ type: "delta", id: "part", text });
      paint(time);
      seen.push(w.replies.value[0]?.text);
    }
    return {
      turn: "t",
      page: {
        data: [
          {
            id: "t",
            status: "completed",
            items: [{ type: "agentMessage", id: "part", text: "final" }],
          },
        ],
      },
    };
  });
  try {
    w.draft.value = "send";
    await w.send();
    expect(seen).toEqual([long, long, long, long + "甲乙丙", long + "甲乙丙"]);
    expect(w.finish).toHaveBeenCalledTimes(1);
    expect(w.finish.mock.calls[0]).toMatchObject([
      { data: [{ items: [{ text: "final" }] }] },
    ]);
    expect(w.replies.value).toEqual([]);
  } finally {
    globalThis.requestAnimationFrame = original;
  }
});
