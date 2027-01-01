import { expect, test } from "bun:test";
import { ReadingSessions, localReading } from "../src/readingSessions";
import { useReader } from "../src/useReader";
import { catchUp, type Timeline } from "../src/timeline";
import { foregroundReads } from "../src/foreground";

function history(count = 20, text = "正文"): Timeline {
  return {
    rows: Array.from({ length: count }, (_, i) => ({
      id: String(i),
      messages: [{ key: i + ":0", user: false, text }],
    })),
    cursor: "older",
    inputRevision: "never-reuse",
    desktopModel: "old",
    effectivePermission: null,
  };
}

test("restore displays the entire reading without promoting it to live chat state", async () => {
  const reader = useReader();
  const original = history();
  await reader.show(original, "first", "a");
  reader.reset();
  const entry = reader.sessions.get("a")!;
  expect(entry.page.rows).toBe(original.rows);
  expect(entry.page.inputRevision).toBeUndefined();
  expect(entry.page.desktopModel).toBeUndefined();
  expect(entry.page.effectivePermission).toBeUndefined();
  await reader.restore("a", entry);
  expect(reader.chat.value.length).toBe(20);
  expect(reader.timeline.value).toEqual({ rows: [] });
  const latest = history(20, "更新");
  await reader.show(latest, "refresh", "a");
  expect(reader.restored.value).toBeUndefined();
  expect(reader.timeline.value).toBe(latest);
  expect(reader.chat.value[0].text).toBe("更新");
});

test("per-pairing memory keeps recent entries, evicts large histories and drops partial reads", () => {
  const sessions = new ReadingSessions();
  for (let i = 0; i < 8; i++) sessions.remember("a" + i, history());
  sessions.get("a0");
  sessions.remember("a8", history());
  expect(sessions.get("a1")).toBeUndefined();
  expect(sessions.get("a0")).toBeDefined();
  sessions.remember("a0", { ...history(), historyPartial: true });
  expect(sessions.get("a0")).toBeUndefined();
  sessions.remember("big", history(201));
  expect(sessions.get("big")).toBeUndefined();
  sessions.remember("big", history(1, "x".repeat(512 * 1024 + 1)));
  expect(sessions.get("big")).toBeUndefined();
  for (let i = 0; i < 5; i++)
    sessions.remember("full" + i, history(1, "x".repeat(512 * 1024)));
  expect(sessions.get("full0")).toBeUndefined();
  expect(sessions.get("full1")).toBeDefined();
  sessions.clear();
  expect(sessions.get("full4")).toBeUndefined();
});

test("reading from disk never supplies an input revision or pagination cursor", async () => {
  const reader = useReader();
  const copy = localReading([{ user: false, text: "**旧内容**" }]);
  await reader.restore("a", copy);
  expect(reader.restored.value?.local).toBe(true);
  expect(reader.chat.value[0].text).toBe("**旧内容**");
  expect(reader.timeline.value.cursor).toBeUndefined();
  expect(reader.sessions.get("a")).toBeUndefined();
  await reader.show(history(2), "refresh", "a");
  expect(reader.chat.value.map((m) => m.text)).toEqual(["正文", "正文"]);
});

test("returning to the same thread cannot revive a superseded request", async () => {
  const reader = useReader();
  const first = Promise.withResolvers<Timeline>(),
    last = Promise.withResolvers<Timeline>();
  const queue = [first, last];
  const sync = foregroundReads(
    () => true,
    async (valid) => {
      const data = await queue.shift()!.promise;
      if (valid()) await reader.show(data, "refresh", "a");
    },
    () => {
      throw Error("unexpected revocation");
    },
  );
  reader.sessions.remember("a", history());
  const entry = reader.sessions.get("a")!;
  await reader.restore("a", entry);
  const visit = reader.restored.value;
  sync.schedule(0);
  await Bun.sleep(20);
  sync.cancel();
  await reader.restore("b", { page: history(1, "B") });
  await reader.restore("a", entry);
  expect(reader.restored.value).not.toBe(visit);
  sync.schedule(0);
  await Bun.sleep(20);
  last.resolve(history(1, "最新"));
  await Bun.sleep(10);
  first.resolve(history(1, "迟到"));
  await Bun.sleep(10);
  expect(reader.chat.value[0].text).toBe("最新");
  sync.cancel();
});

test("older loaded pages survive overlap but not a gap after switching", async () => {
  const reader = useReader();
  await reader.show(history(60), "older", "a");
  const page = reader.sessions.get("a")!.page;
  const next = history(61);
  next.rows = next.rows.slice(41);
  const merged = await catchUp(page, next, async () => {
    throw Error("unnecessary read");
  });
  expect(merged.rows.length).toBe(61);
  const replacement = history(1);
  replacement.rows[0].id = "new";
  replacement.cursor = undefined;
  expect(await catchUp(page, replacement, async () => history())).toBe(
    replacement,
  );
});
