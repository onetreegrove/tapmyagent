import { test, expect } from "bun:test";
import { accountName, windowName, dateTime } from "../src/account";
test("windows are named by actual duration, never by primary versus secondary", () => {
  expect([10080, 300, 5].map(windowName)).toEqual(["每周", "5 小时", "5 分钟"]);
  expect(dateTime()).toBe("时间未知");
  expect(accountName(null)).toBe("未登录");
  expect(
    accountName({
      type: "chatgpt",
      email: "qa@example.invalid",
      plan: "plus",
      userId: "hidden",
    }),
  ).toBe("qa@example.invalid · plus");
});
