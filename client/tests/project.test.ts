import { expect, test } from "bun:test";
import { insertPath, referenceAt, literal } from "../src/project";
test("project query is only the current explicit mention", () => {
  expect(referenceAt("请看 @src 之后", 7)).toEqual({
    start: 3,
    end: 7,
    query: "src",
  });
  expect(referenceAt("请看@源码", 5)?.query).toBe("源码");
  expect(referenceAt("foo@bar", 7)).toBeUndefined();
  expect(referenceAt("@abc done", 9)).toBeUndefined();
  expect(referenceAt("@" + "x".repeat(129), 130)).toBeUndefined();
  expect(referenceAt("看：@测试", 5)?.query).toBe("测试");
});
test("paths preserve text on both sides, quote spaces and return the caret", () => {
  const result = insertPath("看 @foo 之后", 2, 6, "src/a b.ts");
  expect(result.text).toBe('看 "src/a b.ts" 之后');
  expect(result.text.slice(result.caret)).toBe(" 之后");
  expect(insertPath("@x", 0, 2, "lib/")).toEqual({ text: "lib/ ", caret: 5 });
});
test("direction overrides are visible in file changes", () => {
  expect(literal("+a\u202eb\n-c")).toBe("+a\\u202eb\n-c");
});

import { inputToken } from "../src/project";
test("references only query explicit triggers, desktop slash commands start at column zero", () => {
  expect(inputToken("用$test", 6)?.trigger).toBe("$");
  expect(inputToken("@plugin", 7)?.query).toBe("plugin");
  expect(inputToken("/run-", 5)?.trigger).toBe("/");
  for (const s of ["a/b", "x$token", " /run", "/run/", "user@example.org"])
    expect(inputToken(s, s.length)).toBeUndefined();
});
