import { test, expect } from "bun:test";
import { groupThreads, changedRows, withFocus } from "../src/directory";
import { decode, locateTurn } from "../src/timeline";
const rows = Array.from({ length: 114 }, (_, i) => ({
  id: "row" + i,
  name: "标题" + i,
  cwd: "/apps/client",
  projectKey: i < 53 ? "p:a" : "p:b",
  preview: "简述" + i,
}));
const data = {
  data: rows,
  projects: [
    { key: "p:a", name: "同名", folders: ["/apps/client"] },
    { key: "p:b", name: "同名", folders: ["/apps/client", "/Second"] },
  ],
};
test("groups use project identities even with the same folder and name", () => {
  const groups = groupThreads(data, "", true);
  expect(groups.map((g) => g.rows.length)).toEqual([53, 61]);
  expect(groupThreads(data, "second", true).map((g) => g.key)).toEqual(["p:b"]);
  expect(groupThreads(data, "简述108", false)[0].rows).toEqual([rows[108]]);
  expect(groupThreads(data, "同名", false)[0].rows).toHaveLength(114);
});
test("search focus, rename, archive and restore preserve identities", () => {
  const first = rows.slice(0, 50);
  const hit = rows[108];
  const visible = withFocus(first, hit);
  expect(withFocus(visible, hit)).toHaveLength(51);
  const renamed = changedRows(visible, hit, { kind: "rename", name: "修改后" });
  expect(renamed[0].name).toBe("修改后");
  const archived = changedRows(renamed, hit, { kind: "archive" });
  expect(archived).toEqual(first);
  const restored = changedRows(
    archived,
    { ...renamed[0], archived: true },
    { kind: "restore" },
  );
  expect(restored[0]).toMatchObject({
    id: "row108",
    name: "修改后",
    archived: false,
  });
  expect(changedRows(restored, hit, { kind: "restore" })).toHaveLength(51);
});
test("locate an older public item by turn and item, never by repeated text", async () => {
  const page = decode({
    data: [
      {
        id: "recent",
        items: [{ id: "same", type: "agentMessage", text: "same" }],
      },
    ],
    nextCursor: "a",
  });
  const result = await locateTurn(page, "old", "hit", async (cursor) =>
    cursor === "a"
      ? decode({ data: [{ id: "middle" }], nextCursor: "b" })
      : decode({
          data: [
            {
              id: "old",
              items: [
                { type: "agentMessage", id: "a", text: "same" },
                { type: "agentMessage", id: "hit", text: "same" },
              ],
            },
          ],
        }),
  );
  expect(result.key).toBe("old:1");
  expect(result.page.rows.map((t) => t.id)).toEqual([
    "old",
    "middle",
    "recent",
  ]);
  await expect(
    locateTurn(page, "old", "missing", async () => page),
  ).rejects.toThrow();
});
