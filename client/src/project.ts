export type Change = {
  path: string;
  label: string;
  diff: string | null;
  destination: string | null;
};
export type ChangePage = {
  rows: Change[];
  cursor: string | null;
  partial: boolean;
  count: number;
};

export function referenceAt(text: string, caret: number) {
  const m = /(?:^|[\s，。；：（(\p{Script=Han}])@([^\s@]{0,128})$/u.exec(
    text.slice(0, caret),
  );
  if (!m) return;
  return { query: m[1], start: caret - m[1].length - 1, end: caret };
}
export function insertPath(
  text: string,
  start: number,
  end: number,
  name: string,
) {
  const quoted = /[\s"']/.test(name) ? JSON.stringify(name) : name;
  const left =
    text.slice(0, start) + quoted + (/\s/.test(text.charAt(end)) ? "" : " ");
  return { text: left + text.slice(end), caret: left.length };
}
export function literal(text: string) {
  return text.replace(
    /[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g,
    (c) =>
      JSON.stringify(c)
        .slice(1, -1)
        .replace(c, "\\u" + c.charCodeAt(0).toString(16).padStart(4, "0")),
  );
}
