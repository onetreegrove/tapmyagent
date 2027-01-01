import { expect, test } from "bun:test";
import { effectScope, nextTick, ref } from "vue";
import { useCodexFocus } from "../src/useCodexFocus";

test("only the current conversation can refresh or revoke the active profile", async () => {
  const owner = ref("first");
  const thread = ref<string | undefined>("a");
  const calls: string[] = [];
  const events: string[] = [];
  const callbacks: Array<(event: string) => void> = [];
  const scope = effectScope();
  scope.run(() =>
    useCodexFocus(
      owner,
      () => thread.value,
      () => events.push("refresh"),
      () => events.push("revoke"),
      async (profile, id, notify) => {
        calls.push(`${profile}/${id}`);
        callbacks.push(notify);
      },
    ),
  );
  thread.value = "b";
  await nextTick();
  thread.value = "c";
  await nextTick();
  await Bun.sleep(160);
  expect(calls).toEqual(["first/c"]);
  callbacks[0]("changed");
  owner.value = "second";
  callbacks[0]("revoked");
  await nextTick();
  await Bun.sleep(160);
  expect(calls).toEqual(["first/c", "first/null", "second/c"]);
  callbacks[2]("revoked");
  scope.stop();
  callbacks[2]("changed");
  await Bun.sleep(0);
  expect(calls.at(-1)).toBe("second/null");
  expect(events).toEqual(["refresh", "revoke"]);
});
