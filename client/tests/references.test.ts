import { test, expect } from "bun:test";
import { effectScope, nextTick, ref } from "vue";
import { useReferences } from "../src/useReferences";

test("@ lists files first, ignores late results and inserts a full-width mention", async () => {
  const scope = effectScope();
  const draft = ref("");
  const calls: string[] = [];
  let resolve!: (rows: string[]) => void;
  const initial = new Promise<string[]>((done) => {
    resolve = done;
  });
  const menu = scope.run(() =>
    useReferences(
      () => ({
        profile: "test",
        engine: "codex",
        thread: "qa",
        capabilities: ["input.files", "input.apps", "input.plugins"],
      }),
      draft,
      ref([]),
      () => {},
      async <T>(method: string, args: any) => {
        calls.push(args.source || args.request.query);
        if (method === "input_resources") throw Error("offline");
        return (args.request.query ? ["client/"] : await initial) as T;
      },
    ),
  )!;
  menu.editor.value = {
    selectionStart: 0,
    selectionEnd: 0,
    focus() {},
    setSelectionRange(start: number, end: number) {
      this.selectionStart = start;
      this.selectionEnd = end;
    },
  } as HTMLTextAreaElement;
  try {
    menu.start();
    await nextTick();
    await Bun.sleep(15);
    expect(draft.value).toBe("@");
    expect(calls).toEqual([""]);
    draft.value = "看＠client";
    menu.editor.value.setSelectionRange(draft.value.length, draft.value.length);
    menu.locate();
    await Bun.sleep(210);
    resolve(["stale"]);
    await nextTick();
    expect(calls).toEqual(["", "client"]);
    expect(menu.paths.value).toEqual(["client/"]);
    menu.choose("client/");
    await nextTick();
    expect(draft.value).toBe("看client/ ");
    expect(menu.paths.value).toEqual([]);
    menu.start();
    await nextTick();
    menu.switchSource("app");
    await Bun.sleep(15);
    expect(menu.failed.value).toBe(true);
    menu.retry();
    await Bun.sleep(15);
    expect(calls.slice(-2)).toEqual(["app", "app"]);
    menu.switchSource("files");
    await Bun.sleep(15);
    expect(menu.failed.value).toBe(false);
    expect(menu.paths.value).toEqual(["stale"]);
  } finally {
    scope.stop();
  }
});
