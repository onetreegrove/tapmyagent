import { Channel, invoke } from "@tauri-apps/api/core";
import { decodeImage, type Attachment } from "./attachments";

type Frame = { data: string } | { name: string; mime: string; size: number };
const incomplete = "图片读取不完整，请重新选择";
const errors: Record<number, string> = {
  [-1]: "一次最多选择 8 个附件",
  [-2]: "请选择 PNG、JPEG、GIF 或 WebP 图片",
  [-3]: "单个附件最大 16 MiB",
  [-4]: "编码后附件合计不能超过 40 MiB，请减少附件",
};

export async function pickImages(existing: Attachment[]) {
  const stream = new Channel<Frame>();
  try {
    return await collectImages(existing, (slots, budget, receive) => {
      stream.onmessage = receive;
      return invoke<number>("pick_images", { stream, slots, budget });
    });
  } finally {
    // An abandoned channel must not keep the previous draft's image bytes.
    stream.onmessage = () => {};
  }
}

// The native command and its ordered data channel may finish in either
// order. Publish the batch only after all selected images decode.
export async function collectImages(
  existing: Attachment[],
  request: (
    slots: number,
    budget: number,
    receive: (frame: Frame) => void,
  ) => Promise<number>,
  decode = decodeImage,
) {
  const slots = 8 - existing.length;
  let budget =
    40 * 1024 * 1024 - existing.reduce((size, f) => size + f.url.length, 0);
  if (slots <= 0) throw Error(errors[-1]);
  const images: Attachment[] = [];
  const blocks: string[] = [];
  let invalid = false;
  let expected = 0;
  let finish: (() => void) | undefined;
  const count = await request(slots, budget, (frame) => {
    if (invalid) return;
    if ("data" in frame) {
      budget -= frame.data.length;
      if (budget < 0) invalid = true;
      else blocks.push(frame.data);
    } else {
      const head = "data:" + frame.mime + ";base64,";
      budget -= head.length;
      const data = blocks.join("");
      blocks.length = 0;
      if (
        !/^image\/(jpeg|png|webp|gif)$/.test(frame.mime) ||
        !Number.isSafeInteger(frame.size) ||
        frame.size <= 0 ||
        frame.size > 16 * 1024 * 1024 ||
        budget < 0 ||
        data.length !== 4 * Math.ceil(frame.size / 3) ||
        (data.length / 4) * 3 -
          (data.endsWith("==") ? 2 : data.endsWith("=") ? 1 : 0) !==
          frame.size ||
        images.length >= slots
      )
        invalid = true;
      else images.push({ type: "image", name: frame.name, url: head + data });
    }
    if (invalid || images.length === expected) finish?.();
  });
  if (count === 0) return;
  if (count < 0) throw Error(errors[count] || incomplete);
  expected = count;
  if (!invalid && count <= slots && images.length < count) {
    await new Promise<void>((resolve) => {
      const timer = setTimeout(resolve, 15000);
      finish = () => {
        clearTimeout(timer);
        resolve();
      };
    });
  }
  if (invalid || images.length !== count || blocks.length)
    throw Error(incomplete);
  for (const file of images) await decode(file.url);
  return existing.concat(images);
}
