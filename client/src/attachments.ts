const MiB = 1024 * 1024;
export type Attachment = { name: string; url: string; type: "image" | "audio" };
const types = new Map([
  ["image/png", "png"],
  ["image/jpeg", "jpg"],
  ["image/gif", "gif"],
  ["image/webp", "webp"],
  ["audio/mpeg", "mp3"],
  ["audio/wav", "wav"],
  ["audio/x-wav", "wav"],
  ["audio/mp4", "m4a"],
  ["audio/ogg", "ogg"],
  ["audio/webm", "webm"],
]);
function checkSizes(existing: Attachment[], files: File[]) {
  if (files.length + existing.length > 8) throw Error("一次最多选择 8 个附件");
  let size = existing.reduce((n, a) => n + a.url.length, 0);
  for (const f of files) {
    if (!f.size || f.size > 16 * MiB)
      throw Error("附件不能为空，单个最大 16 MiB");
    size += 4 * Math.ceil(f.size / 3) + 64;
    if (size > 40 * MiB)
      throw Error("编码后附件合计不能超过 40 MiB，请减少附件");
  }
}
export function checkFiles(existing: Attachment[], files: File[]) {
  checkSizes(existing, files);
  for (const f of files) {
    if (!types.has(f.type))
      throw Error(
        "仅支持 PNG、JPEG、GIF、WebP 和 MP3、WAV、M4A、OGG、WebM 音频",
      );
  }
}

// Some Android document providers omit the MIME type or report image/jpg.
// Use the same signatures as the native media validator, then decode below.
export async function imageFile(file: File) {
  const bytes = new Uint8Array(await file.slice(0, 12).arrayBuffer());
  const head = String.fromCharCode(...bytes);
  let type: string;
  if (head.startsWith("\x89PNG\r\n\x1a\n")) type = "image/png";
  else if (head.startsWith("\xff\xd8\xff")) type = "image/jpeg";
  else if (head.startsWith("GIF87a") || head.startsWith("GIF89a"))
    type = "image/gif";
  else if (head.startsWith("RIFF") && head.slice(8) === "WEBP")
    type = "image/webp";
  else throw Error("请选择 PNG、JPEG、GIF 或 WebP 图片");
  return file.type === type ? file : new File([file], file.name, { type });
}

export async function prepare(
  existing: Attachment[],
  files: File[],
  kind: Attachment["type"],
) {
  checkSizes(existing, files);
  if (kind === "image") files = await Promise.all(files.map(imageFile));
  else if (files.some((f) => !f.type.startsWith("audio/")))
    throw Error("请选择音频文件");
  checkFiles(existing, files);
  const next = existing.slice();
  for (const file of files) {
    const url = await new Promise<string>((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result));
      reader.onerror = reader.onabort = () =>
        reject(Error("无法读取附件，请重新选择"));
      reader.readAsDataURL(file);
    });
    if (!url.startsWith("data:" + file.type + ";base64,"))
      throw Error("文件类型与所选内容不符");
    if (file.type.startsWith("image/")) {
      await decodeImage(url);
    }
    next.push({
      name: file.name,
      type: file.type.startsWith("image/") ? "image" : "audio",
      url,
    });
  }
  return next;
}

export async function decodeImage(url: string) {
  const preview = new Image();
  preview.src = url;
  try {
    await preview.decode();
  } catch {
    throw Error("无法解码图片，请检查格式或重新选择");
  }
  if (!preview.naturalHeight || !preview.naturalWidth) throw Error("无效图片");
}
