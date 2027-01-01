import { expect, test } from "bun:test";
import { collectImages } from "../src/nativeImages";
import { downloadMessage, type DownloadReceipt } from "../src/remote";

test("native image batches can finish after the picker returns without mixing files", async () => {
  const prior = [{ type: "audio" as const, name: "a", url: "existing" }];
  const decoded: string[] = [];
  const result = await collectImages(
    prior,
    async (slots, budget, send) => {
      expect(slots).toBe(7);
      expect(budget).toBe(40 * 1024 * 1024 - 8);
      send({ data: "YWJj" });
      send({ data: "ZA==" });
      send({ size: 4, mime: "image/png", name: "1.png" });
      setTimeout(() => {
        send({ data: "Zg==" });
        send({ size: 1, mime: "image/jpeg", name: "2.jpg" });
      }, 10);
      return 2;
    },
    async (url) => {
      decoded.push(url);
    },
  );
  expect(result?.map((f) => f.name)).toEqual(["a", "1.png", "2.jpg"]);
  expect(decoded).toEqual([
    "data:image/png;base64,YWJjZA==",
    "data:image/jpeg;base64,Zg==",
  ]);
  expect(prior.length).toBe(1);
});

test("cancel, bad types, truncated data and a full draft never produce attachments", async () => {
  expect(await collectImages([], async () => 0)).toBeUndefined();
  for (const [size, mime] of [
    [4, "image/png"],
    [2, "image/png"],
    [1, "image/svg+xml"],
  ] as const) {
    await expect(
      collectImages([], async (_, __, send) => {
        send({ data: "YQ==" });
        send({ size, mime, name: "x" });
        return 1;
      }),
    ).rejects.toThrow("不完整");
  }
  await expect(collectImages([], async () => -3)).rejects.toThrow("16 MiB");
  await expect(
    collectImages(Array(8).fill({ url: "x" }), async () => 0),
  ).rejects.toThrow("8 个");
});

test("a download needs a verified destination and size, not just a completed write", () => {
  for (const receipt of [
    true,
    false,
    {},
    null,
    { verified: false },
    { verified: true, size: 10 },
    { verified: true, path: "x", size: -1 },
  ])
    expect(() => downloadMessage(receipt as DownloadReceipt)).toThrow("回读");
  expect(downloadMessage({ cancelled: true })).toBe("已取消保存");
  expect(
    downloadMessage({
      verified: true,
      path: "Download/TapMyAgent/app (1).apk",
      size: 200,
    }),
  ).toContain("app (1).apk");
});
