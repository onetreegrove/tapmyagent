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

export type DownloadReceipt =
  | { cancelled: true }
  | { verified: false }
  | { verified: true; path: string; size: number };

export function downloadMessage(receipt: DownloadReceipt) {
  if (
    receipt &&
    typeof receipt === "object" &&
    "cancelled" in receipt &&
    receipt.cancelled
  )
    return "已取消保存";
  if (
    !receipt ||
    typeof receipt !== "object" ||
    !("verified" in receipt) ||
    receipt.verified !== true ||
    !receipt.path?.trim() ||
    !Number.isSafeInteger(receipt.size) ||
    receipt.size < 0
  )
    throw Error("无法回读核对目标文件，请检查所选位置或换一个保存位置");
  return (
    "已保存并校验 · " +
    receipt.path +
    "（" +
    receipt.size.toLocaleString() +
    " 字节）"
  );
}
