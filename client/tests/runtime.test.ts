import { groups, appendActivity } from "../src/runtime";
import { test, expect } from "bun:test";
test("same item completes in place, unrelated terminal input stays separate", () => {
  const item = {
    title: "终端输入",
    detail: "x",
    id: "one",
    process: "a",
    turn: "t",
  };
  const rows = appendActivity([item], { ...item, detail: "y" });
  expect(rows[0].detail).toBe("xy");
  expect(appendActivity(rows, { ...item, turn: "other" })).toHaveLength(2);
  expect(appendActivity(rows, { ...item, process: "other" })).toHaveLength(2);
});
test("turn groups keep exact IDs and count patch bodies only", () => {
  const row = {
    turn: "12345678a",
    path: "a",
    destination: null,
    label: "修改",
    diff: "--- a\n+++ b\n@@ -1 +1 @@\n-a\n+b",
  };
  const g = groups([
    row,
    { ...row, path: "b", diff: null },
    { ...row, turn: "12345678b" },
  ]);
  expect(g).toHaveLength(2);
  expect([g[0].files.size, g[0].plus, g[0].minus, g[0].missing]).toEqual([
    2, 1, 1, 1,
  ]);
});
