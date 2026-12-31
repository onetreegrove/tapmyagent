import { test, expect } from "bun:test";
import { intent, insertPhrase, phrases } from "../src/tools";
test("only explicit Codex prefixes select a confirmation dialog", () => {
  expect(intent("!echo QA")).toEqual({ kind: "shell", input: "echo QA" });
  expect(intent("/review foo\nbar")).toEqual({
    kind: "review",
    input: "foo\nbar",
  });
  for (const s of ["hello!", " /goal", "/goals", "/compact/path"])
    expect(intent(s)).toBeUndefined();
});
test("phrase edits are local to a profile and replace only selected text", () => {
  const data = { profile: "one", version: 1, items: ["abc"] };
  expect(phrases(data, "one")).toEqual(["abc"]);
  expect(() => phrases(data, "two")).toThrow();
  expect(() => phrases({ ...data, items: [""] }, "one")).toThrow();
  expect(insertPhrase("xyz", 1, 2, "abc")).toEqual({ text: "xabcz", caret: 4 });
});
