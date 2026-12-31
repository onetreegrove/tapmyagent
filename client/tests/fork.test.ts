import { test, expect } from "bun:test";
import { decode, prepend } from "../src/timeline";
import { forkPoints, branchPosition } from "../src/fork";

test("only terminal historical turns are selectable, newest first, by exact id", () => {
  const page = decode({
    data: [
      { id: "pending", status: "completed" },
      { id: "live", status: "inProgress" },
      { id: "tracked", status: "completed" },
      { id: "unknown" },
      { id: "failed", status: "failed" },
      { id: "stopped", status: "interrupted" },
      { id: "normal", status: "completed" },
    ],
  });
  expect(forkPoints(page, "tracked").map((p) => p.id)).toEqual([
    "failed",
    "stopped",
    "normal",
  ]);
});
test("older turns with repeated text and attachments keep their exact branch point", () => {
  const turn = (id: string) => ({
    id,
    status: "completed",
    items: [
      {
        type: "userMessage",
        content: [{ type: "text", text: "同一条\n提问" }, { type: "image" }],
      },
      { type: "agentMessage", text: "回复" },
    ],
  });
  const page = prepend(
    decode({ data: [turn("later")], nextCursor: "more" }),
    decode({ data: [turn("later"), turn("early")] }),
  );
  const [later, early] = forkPoints(page);
  expect(early).toEqual({
    id: "early",
    label: "同一条 提问",
    position: "第 1 轮",
    message: "early:0",
    attachments: 1,
  });
  expect(later.message).toBe("later:0");
  expect(branchPosition(early, false)).toContain("截至第 1 轮");
  expect(forkPoints({ ...page, cursor: "older" })[1].position).toBe(
    "倒数第 2 轮",
  );
  expect(branchPosition(later, true)).toContain("完整会话");
});
