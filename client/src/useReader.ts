import { computed, nextTick, ref, shallowRef } from "vue";
import type { Timeline } from "./timeline";

export function useReader() {
  const main = ref<HTMLElement>();
  const timeline = shallowRef<Timeline>({ rows: [] });
  const chat = computed(() =>
    timeline.value.rows.flatMap((row) => row.messages),
  );
  const unread = ref(false);

  function nearEnd() {
    const el = main.value;
    return !el || el.scrollHeight - el.clientHeight - el.scrollTop < 48;
  }
  function scrolled() {
    if (nearEnd()) unread.value = false;
  }
  function jump(end: boolean) {
    const el = main.value;
    if (el) el.scrollTop = end ? el.scrollHeight : 0;
    if (end) unread.value = false;
  }
  function reset() {
    timeline.value = { rows: [] };
    unread.value = false;
  }
  function anchor(el: HTMLElement) {
    // Compare message coordinates instead of scroll heights: an update may
    // add text both above and below the viewport.
    const articles = el.getElementsByTagName("article");
    const top = el.getBoundingClientRect().top;
    let low = 0,
      high = articles.length;
    while (low < high) {
      const mid = (low + high) >>> 1;
      if (articles[mid].getBoundingClientRect().bottom < top) low = mid + 1;
      else high = mid;
    }
    const node = articles[low];
    if (!node) return;
    const offset = node.getBoundingClientRect().top - top;
    return () => {
      if (!node.isConnected) return false;
      el.scrollTop +=
        node.getBoundingClientRect().top -
        el.getBoundingClientRect().top -
        offset;
      return true;
    };
  }
  async function show(
    next: Timeline,
    mode: "first" | "refresh" | "older" | "demo",
  ) {
    const follow = mode === "first" || (mode === "refresh" && nearEnd());
    const restore = !follow && main.value && anchor(main.value);
    const last = chat.value.at(-1);
    timeline.value = next;
    const fresh = chat.value.at(-1);
    if (
      mode === "refresh" &&
      !follow &&
      (last?.key !== fresh?.key || last?.text !== fresh?.text)
    )
      unread.value = true;
    await nextTick();
    if (mode === "demo") jump(false);
    else if (follow || (mode === "refresh" && !restore)) jump(true);
    else if (restore && !restore()) jump(true);
  }
  return { main, nearEnd, timeline, chat, unread, show, jump, scrolled, reset };
}
