import { remotePath } from "./remote";
import { marked, type Token, type MarkedToken, type Tokens } from "marked";
import { h, type Component, type VNodeChild } from "vue";

export function webUrl(raw: string) {
  if (
    raw.length > 4096 ||
    !/^https?:\/\//i.test(raw) ||
    /[\u0000-\u001f\u007f\\]/.test(raw)
  )
    return;
  try {
    const u = new URL(raw);
    if (!u.username && !u.password && u.hostname) return u;
  } catch {
    /* render malformed links as text */
  }
}
export const dataImage = (raw: string) =>
  raw.length <= 24 * 1024 * 1024 &&
  /^data:image\/(?:png|jpeg|webp|gif);base64,[a-z\d+/]+=*$/i.test(raw);

// Render a fixed vocabulary of Vue nodes. HTML from conversations is plain
// text, and attributes always originate here, never in a message.
export function renderMessage(
  text: string,
  code: Component,
  link: Component,
): VNodeChild[] {
  // Standalone paths and inline code often replace Markdown links in CLI replies.
  // Do not autolink arbitrary fragments of commands or fenced code.
  function standalone(value: string) {
    const path = value.trim();
    if (!/^(?:\/|file:\/\/\/|\.\/)[^\r\n]+\.[a-z0-9]{1,12}$/i.test(path) || !remotePath(path))
      return;
    return h(link, { href: path, label: path, image: false });
  }
  function nodes(tokens: Token[], depth = 0): VNodeChild[] {
    if (depth > 24) return [tokens.map((t) => t.raw).join("")];
    const children = (ts: Token[]) => nodes(ts, depth + 1);
    return tokens.map((token): VNodeChild => {
      const t = token as MarkedToken;
      switch (t.type) {
        case "space":
        case "def":
          return null;
        case "paragraph":
          return h("p", children(t.tokens));
        case "heading":
          return h("h" + t.depth, children(t.tokens));
        case "strong":
        case "em":
        case "del":
        case "blockquote":
          return h(t.type, children(t.tokens));
        case "hr":
        case "br":
          return h(t.type);
        case "list":
          return h(
            t.ordered ? "ol" : "ul",
            { start: t.ordered ? t.start : undefined },
            children(t.items),
          );
        case "list_item":
          return h("li", children(t.tokens));
        case "checkbox":
          return h("input", {
            type: "checkbox",
            disabled: true,
            checked: t.checked,
          });
        case "codespan":
          return h("code", standalone(t.text) ?? t.text);
        case "code":
          return h(code, { text: t.text });
        case "table": {
          const row = (cells: Tokens.TableCell[]) =>
            h(
              "tr",
              cells.map((c) =>
                h(
                  c.header ? "th" : "td",
                  { style: { textAlign: c.align ?? "left" } },
                  children(c.tokens),
                ),
              ),
            );
          return h("div", { class: "message-table" }, [
            h("table", [
              h("thead", [row(t.header)]),
              h("tbody", t.rows.map(row)),
            ]),
          ]);
        }
        case "link":
        case "image":
          return h(link, {
            href: t.href,
            label: t.text,
            image: t.type === "image",
          });
        case "text":
          return t.tokens ? children(t.tokens) : (standalone(t.text) ?? t.text);
        case "escape":
          return t.text;
        default:
          return t.raw;
      }
    });
  }
  try {
    return nodes(marked.lexer(text, { gfm: true, breaks: true }));
  } catch {
    return [text];
  }
}
