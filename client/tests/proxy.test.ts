import { test, expect } from "bun:test";
import { editor, payload, uptime, type Route } from "../src/proxy";

const row: Route = {
  id: "qa",
  name: "office",
  address: "https://[::1]:8443/",
  auth: "bearer",
  username: "",
  fingerprint: "",
  localDns: false,
  hasHeaders: true,
  hasSecret: true,
  hasKey: false,
  saved: true,
  bound: [],
};

test("editing distinguishes keeping sealed values from clearing headers or replacing credentials", () => {
  const d = editor(row);
  expect(d.host).toBe("[::1]:8443");
  expect(d.secret).toBe("");
  expect(d.headers).toBe("");
  expect(payload(d).headers).toBeNull();
  expect(payload(d).secret).toBeNull();
  d.replaceHeaders = true;
  d.secret = "new";
  expect(payload(d).headers).toBe("");
  expect(payload(d).secret).toBe("new");
  expect(payload(d).address).toBe("https://[::1]:8443");
});
test("rejects proxy userinfo, paths and unsupported combinations before IPC", () => {
  const d = editor();
  for (const host of [
    "https://host",
    "a@host",
    "host?x",
    "host/path",
    "host#fragment",
    "a b",
  ]) {
    d.host = host;
    expect(() => payload(d)).toThrow();
  }
  d.host = "jump";
  d.protocol = "ssh";
  expect(() => payload(d)).toThrow();
  d.auth = "key";
  d.clearSecret = true;
  d.privateKey = "selected";
  expect(payload(d).secret).toBe("");
  expect(payload(d).privateKey).toBe("selected");
});
test("gateway uptime uses seconds and whole minutes", () => {
  expect([0, 60, 3780].map(uptime)).toEqual([
    "0 秒",
    "1 分钟",
    "1 小时 3 分钟",
  ]);
});
