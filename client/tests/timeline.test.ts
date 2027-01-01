import { expect, test } from "bun:test";
import {
  ChatPreviews,
  decode,
  prepend,
  catchUp,
  reconcile,
  type Timeline,
} from "../src/timeline";

function page(ids: number[], nextCursor?: string): Timeline {
  return decode({
    nextCursor,
    data: ids.map((i) => ({
      id: String(i),
      items: [
        { type: "userMessage", content: [{ text: "问题 " + i }] },
        { type: "commandExecution", text: "hidden" },
        { type: "agentMessage", text: "答复 " + i },
      ],
    })),
  });
}

test("overlapping pages preserve the order and identity of 1000 messages", () => {
  let history = page([500], "500");
  for (let i = 500; i > 1; i--)
    history = prepend(history, page([i, i - 1], String(i - 1)));
  const messages = history.rows.flatMap((t) => t.messages);
  expect(messages.length).toBe(1000);
  expect(new Set(messages.map((m) => m.key)).size).toBe(1000);
  expect(messages[0].text).toBe("问题 1");
  expect(messages.at(-1)?.text).toBe("答复 500");
});
test("reconnect fills a gap, replaces a partial reply and keeps the oldest cursor", async () => {
  const history = page([4, 3, 2], "older");
  history.rows[2].messages.pop();
  const restored = await catchUp(
    history,
    page([7, 6], "middle"),
    async (cursor) => {
      expect(cursor).toBe("middle");
      return page([5, 4], "earlier");
    },
  );
  expect(restored.cursor).toBe("older");
  expect(restored.rows.map((t) => t.id)).toEqual([
    "2",
    "3",
    "4",
    "5",
    "6",
    "7",
  ]);
  expect(restored.rows[0]).toBe(history.rows[0]);
  expect(restored.rows[2].messages.length).toBe(2);
});
test("failed catch-up leaves the previous transcript untouched", async () => {
  const history = page([4, 3, 2], "older");
  await expect(
    catchUp(history, page([7, 6], "more"), async () => {
      throw Error("offline");
    }),
  ).rejects.toThrow("offline");
  expect(history).toEqual(page([4, 3, 2], "older"));
});
test("disjoint histories stay separate and catch-up is bounded", async () => {
  let calls = 0;
  const result = await catchUp(page([1]), page([100], "a"), async () =>
    page([100 - ++calls], String(calls)),
  );
  expect(calls).toBe(4);
  expect(result.rows.map((r) => r.id)).toEqual(["96", "97", "98", "99", "100"]);
});
test("an unchanged cursor cannot cause infinite pagination", () => {
  const result = prepend(page([3], "same"), page([3, 2], "same"));
  expect(result.cursor).toBeUndefined();
});

test("older pages cannot overwrite the displayed AGY input revision", async () => {
  const current = { ...page([5, 4], "earlier"), inputRevision: "old" };
  const loaded = prepend(current, page([3, 2], "oldest"));
  expect(loaded.inputRevision).toBe("old");
  const fresh = { ...page([6, 5], "new"), inputRevision: "latest" };
  const updated = await catchUp(loaded, fresh, async () => page([]));
  expect(updated.inputRevision).toBe("latest");
  const partial = decode({
    data: [{ id: "6" }],
    historyPartial: true,
    nextCursor: "new",
  });
  const synced = await catchUp(updated, partial, async () => page([]));
  expect(synced.inputRevision).toBeUndefined();
  expect(synced.historyPartial).toBe(true);
});

test("chat previews are bounded, display only, and cleared on pairing change", () => {
  const previews = new ChatPreviews();
  for (let i = 0; i < 6; i++) previews.remember("codex:" + i, page([3, 2, 1]));
  expect(previews.get("codex:0")).toEqual([]);
  expect(previews.get("agy:5")).toEqual([]);
  expect(previews.get("codex:5")).toEqual([
    { user: true, text: "问题 2" },
    { user: false, text: "答复 2" },
    { user: true, text: "问题 3" },
    { user: false, text: "答复 3" },
  ]);
  previews.remember("codex:5", { ...page([4]), historyPartial: true });
  expect(previews.get("codex:5")).toEqual([]);
  previews.clear();
  expect(previews.get("codex:4")).toEqual([]);
});

test("foreground keeps untouched message identities, but not changed text or input revisions", () => {
  const old = page([2, 1], "cursor");
  expect(reconcile(old, page([2, 1], "cursor"))).toBe(old);
  const changed = page([3, 2, 1], "cursor");
  changed.rows[1].messages[1].text = "变更";
  const appended = reconcile(old, changed);
  expect(appended.rows[0]).toBe(old.rows[0]);
  expect(appended.rows[1].messages[1].text).toBe("变更");
  expect(appended.rows.length).toBe(3);
  for (const field of [
    { inputRevision: "new" },
    { historyPartial: true },
    { cursor: "earlier" },
    { desktopModel: "updated" },
  ]) {
    expect(reconcile(old, { ...old, ...field })).not.toBe(old);
  }
  const complete = page([2, 1], "cursor");
  complete.rows[1].status = "completed";
  expect(reconcile(old, complete).rows[1].status).toBe("completed");
});
test("a long answer still provides a bounded preview on a slow connection", () => {
  const cache = new ChatPreviews();
  const large = page([1]);
  large.rows[0].messages[1].text = "x".repeat(50000) + "end";
  cache.remember("chat", large);
  const text = cache.get("chat")[0].text;
  expect(text.length).toBeLessThan(4100);
  expect(text.endsWith("end")).toBe(true);
});
