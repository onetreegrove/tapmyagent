import { expect, test } from "bun:test";
import { h } from "vue";
import { renderToString } from "vue/server-renderer";
import { dataImage, renderMessage, webUrl } from "../src/markdown";
const render = (s: string) =>
  renderToString(
    h(
      "article",
      renderMessage(
        s,
        ({ text }: any) => h("pre", text),
        ({ label }: any) => h("span", label),
      ),
    ),
  );
test("headings, tasks, ordered lists, escaped pipes, inline code and open fences", async () => {
  const s = await render(
    "# 开始\n\n3. **检查**\n4. 下一项\n\n- [x] done\n\n| 表 | 值 |\n|---|---:|\n| a\\|b | 42 |\n\n~~~ts\nconst a=1\n  next",
  );
  for (const part of [
    "<h1>开始",
    '<ol start="3"',
    "<strong>检查",
    "checkbox",
    "<table>",
    "a|b",
    "<pre>const a=1\n  next</pre>",
  ])
    expect(s).toContain(part);
});
test("HTML is inert and unsupported links never become navigation targets", async () => {
  expect(await render("<img src=x onerror=alert(1)>")).not.toContain("<img");
  for (const link of [
    "javascript:void(0)",
    "file:///x",
    "//host",
    "https://a@b",
    "https://a\\b",
    "data:text/html,a",
  ])
    expect(webUrl(link)).toBeUndefined();
  expect(webUrl("https://host/a")?.host).toBe("host");
  expect(dataImage("data:image/svg+xml;base64,AAAA")).toBe(false);
  expect(dataImage("data:image/png;base64,AAAA")).toBe(true);
});

import { remotePath } from "../src/remote";
test("project links preserve spaces but reject cross-root navigation", () => {
  expect(remotePath("file:///work/a%20b.txt#L4")).toBe("/work/a b.txt");
  expect(remotePath("./src/app.ts:4:1")).toBe("src/app.ts");
  for (const raw of [
    "file://remote/file",
    "../../secret",
    "a/%2E%2E/foo",
    "https://site",
    "a%00",
    "//host/path",
    ".hidden",
    "data:text/html,x",
    "a%zz",
  ])
    expect(remotePath(raw)).toBeUndefined();
});

test("standalone project paths offer file actions without linking code blocks or commands", async () => {
  expect(await render("/work/out/app.apk")).toContain("<span>/work/out/app.apk</span>");
  expect(await render("`./build/a b.zip`")).toContain("<span>./build/a b.zip</span>");
  for (const value of ["cat /work/a.txt", "/work/../secret.txt", "~~~\n/work/a.txt\n~~~"])
    expect(await render(value)).not.toContain("<span>");
});
