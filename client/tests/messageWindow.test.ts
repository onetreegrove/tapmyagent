import { expect, test } from "bun:test";
import { batch, estimate, windowStart } from "../src/messageWindow";
import { useReader } from "../src/useReader";

test("history starts at the tail and moves in batches during a fling", () => {
  for (const size of [1, batch, batch + 1, 200, 1200]) {
    let start = windowStart(size, size);
    expect(start).toBe(Math.max(0, size - batch));
    let changes = 0;
    for (let i = size - 1; i >= 0; i--) {
      const next = windowStart(size, i, start);
      if (next !== start) changes++;
      expect(next <= i && i < next + batch).toBe(true);
      expect(next >= 0 && next <= Math.max(0, size - batch)).toBe(true);
      start = next;
    }
    expect(start).toBe(0);
    expect(changes).toBeLessThanOrEqual(Math.ceil(size / 4));
    expect(windowStart(size, size - 1, start)).toBe(Math.max(0, size - batch));
  }
});

test("placeholder estimates are bounded even for very large messages", () => {
  const message = { key: "a", user: true, text: "x" };
  const small = estimate(message);
  expect(small).toBeGreaterThan(0);
  expect(estimate({ ...message, text: "x".repeat(1000) })).toBeGreaterThan(
    small,
  );
  expect(estimate({ ...message, text: "x".repeat(1000000) })).toBeLessThan(
    1600,
  );
});

test("a delayed jump cannot scroll a newly opened conversation", async () => {
  const reader = useReader();
  const page = { scrollTop: 36, scrollHeight: 1000 } as HTMLElement;
  reader.main.value = page;
  reader.historyList.value = { reveal: () => true, scrolled() {} };
  const pending = reader.jump(true);
  reader.historyList.value = undefined;
  await pending;
  expect(reader.main.value.scrollTop).toBe(36);
});
