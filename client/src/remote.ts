import type { InjectionKey } from "vue";
export type PreviewTarget = {
  profile: string;
  engine: string;
  thread: string;
  path: string;
};
export const openRemote: InjectionKey<
  () => ((path: string) => void) | undefined
> = Symbol("open-remote");
export function remotePath(raw: string) {
  if (
    !raw ||
    raw.length > 4096 ||
    raw.startsWith("//") ||
    raw.startsWith("#") ||
    (/^[a-z][a-z\d+.-]*:/i.test(raw) && !raw.startsWith("file:///"))
  )
    return;
  try {
    const path = decodeURIComponent(
      raw
        .replace(/^file:\/\//, "")
        .replace(/#L\d+(?:-L?\d+)?$/, "")
        .replace(/:\d+(?::\d+)?$/, ""),
    ).replace(/^\.\//, "");
    if (
      !path ||
      path.startsWith("//") ||
      /[\u0000-\u001f\u007f\\?#]/.test(path) ||
      path.split("/").some((p) => p.startsWith(".")) ||
      path.endsWith("/")
    )
      return;
    return path;
  } catch {
    return;
  }
}
