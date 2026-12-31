import { test, expect } from "bun:test";
import { checkFiles } from "../src/attachments";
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
