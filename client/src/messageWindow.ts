import type { Msg } from "./timeline";

// Keep enough neighbours for a fling. The guard band prevents remounting
// rows on every scroll event, especially at the two ends of the transcript.
export const batch = 24;
export function windowStart(count: number, index: number, start?: number) {
  const last = Math.max(0, count - batch);
  if (
    start !== undefined &&
    start <= last &&
    (start === 0 || index >= start + 6) &&
    (start === last || index < start + batch - 9)
  )
    return start;
  return Math.max(0, Math.min(last, index - 10));
}

// Used only before the first visit. Real heights are retained by message
// identity, never by text, across windows of this mounted conversation.
export function estimate(message: Msg) {
  const lines = Math.ceil(message.text.length / 26);
  return (message.user ? 30 : 54) + 24 * Math.min(60, Math.max(1, lines));
}

export function streamInterval(chars: number) {
  return chars >= 16000 ? 120 : chars >= 2000 ? 64 : 0;
}
