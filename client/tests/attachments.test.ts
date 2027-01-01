import { test, expect } from "bun:test";
import { checkFiles, imageFile } from "../src/attachments";
test("enforce type, raw size, count and total wire size before reading files", () => {
  const sample = (type: string, size: number) => ({ type, size }) as File;
  const png = sample("image/png", 16 * 1024 * 1024);
  expect(() => checkFiles([], [png, sample("audio/mpeg", 100)])).not.toThrow();
  for (const list of [
    [sample("text/html", 20)],
    [sample("image/gif", 0)],
    [sample("image/webp", png.size + 1)],
    [png, png],
    Array(9).fill(sample("audio/wav", 100)),
  ])
    expect(() => checkFiles([], list)).toThrow();
});

test("Android image provider MIME is normalized without changing the bytes", async () => {
  for (const type of ["", "image/jpg", "application/octet-stream"]) {
    const jpeg = new File([new Uint8Array([255, 216, 255, 42])], "photo", {
      type,
    });
    const normalized = await imageFile(jpeg);
    expect(normalized.type).toBe("image/jpeg");
    expect(normalized.name).toBe("photo");
    expect(await normalized.arrayBuffer()).toEqual(await jpeg.arrayBuffer());
  }
  await expect(
    imageFile(new File(["<svg/>"], "fake.png", { type: "image/png" })),
  ).rejects.toThrow("PNG");
});
