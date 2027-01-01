import { test, expect } from "bun:test";
import { foregroundReads } from "../src/foreground";

test("overlapping visibility and network events share one read, and navigation wins", async () => {
  const pending = Promise.withResolvers<void>();
  let requests = 0,
    applied = 0;
  const sync = foregroundReads(
    () => true,
    async (current) => {
      requests++;
      await pending.promise;
      if (current()) applied++;
    },
    () => {},
  );
  sync.schedule(0);
  sync.schedule(0);
  await Bun.sleep(20);
  sync.schedule(0);
  await Bun.sleep(10);
  expect(requests).toBe(1);
  sync.cancel();
  pending.resolve();
  await Bun.sleep(10);
  expect(applied).toBe(0);
  sync.schedule(0);
  await Bun.sleep(10);
  expect(applied).toBe(1);
  sync.cancel();
});

test("quiet failures can recover, revoked access is never retried", async () => {
  let state = "other";
  let revoked = 0;
  const sync = foregroundReads(
    () => true,
    async () => {
      if (state) throw { kind: state, message: "offline" };
    },
    () => revoked++,
  );
  sync.schedule(0);
  await Bun.sleep(15);
  expect(sync.warning.value).toBe("offline");
  state = "";
  sync.schedule(0);
  await Bun.sleep(15);
  expect(sync.warning.value).toBe("");
  state = "revoked";
  sync.schedule(0);
  await Bun.sleep(15);
  expect(revoked).toBe(1);
  sync.cancel();
});

test("a transient foreground failure backs off without replaying a cancelled request", async () => {
  let count = 0;
  const sync = foregroundReads(
    () => true,
    async () => {
      if (++count === 1) throw { kind: "transient" };
    },
    () => {},
  );
  sync.schedule(0);
  await Bun.sleep(50);
  expect(count).toBe(1);
  expect(sync.warning.value).toBe("");
  await Bun.sleep(1050);
  expect(count).toBe(2);
  sync.schedule(50);
  sync.cancel();
  await Bun.sleep(80);
  expect(count).toBe(2);
});
