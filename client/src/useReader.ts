import { computed, nextTick, ref, shallowRef } from "vue";
import {
  ReadingSessions,
  type Reading,
  type Position,
} from "./readingSessions";
import type { Timeline } from "./timeline";

function position(el: HTMLElement): Position {
  const articles = el.querySelectorAll<HTMLElement>("article[data-message]");
  const top = el.getBoundingClientRect().top;
  let low = 0,
    high = articles.length;
  while (low < high) {
    const mid = (low + high) >>> 1;
    if (articles[mid].getBoundingClientRect().bottom < top) low = mid + 1;
    else high = mid;
  }
  const node = articles[low];
  return {
    message: node?.dataset.message,
    offset: node ? node.getBoundingClientRect().top - top : 0,
    top: el.scrollTop,
  };
}

function restorePosition(el: HTMLElement, saved: Position) {
  const node =
    saved.message &&
    el.querySelector<HTMLElement>(
      'article[data-message="' + CSS.escape(saved.message) + '"]',
    );
  if (node)
    el.scrollTop +=
      node.getBoundingClientRect().top -
      el.getBoundingClientRect().top -
      saved.offset;
  else el.scrollTop = saved.top;
}

export function useReader() {
  const main = ref<HTMLElement>();
  const historyList = shallowRef<{
    reveal: (target: string | boolean) => boolean;
    scrolled: (el: HTMLElement) => void;
  }>();
  const timeline = shallowRef<Timeline>({ rows: [] });
  const restored = shallowRef<Reading>();
  const screen = computed(() => restored.value?.page ?? timeline.value);
  const chat = computed(() => screen.value.rows.flatMap((row) => row.messages));
  const unread = ref(false);
  const sessions = new ReadingSessions();
  let displayed = "";

  function nearEnd() {
    const el = main.value;
    return !el || el.scrollHeight - el.clientHeight - el.scrollTop < 48;
  }
  function scrolled() {
    if (main.value) historyList.value?.scrolled(main.value);
    if (unread.value && nearEnd()) unread.value = false;
  }
  async function jump(end: boolean) {
    const el = main.value;
    const list = historyList.value;
    if (list?.reveal(end)) await nextTick();
    if (list !== historyList.value || el !== main.value) return;
    if (el) el.scrollTop = end ? el.scrollHeight : 0;
    if (end) unread.value = false;
  }
  function bookmark() {
    const el = main.value;
    if (!displayed || !el?.clientHeight) return;
    const entry = sessions.get(displayed);
    if (!entry) return;
    entry.position = nearEnd() ? undefined : position(el);
    entry.unread = unread.value;
  }
  function reset() {
    bookmark();
    displayed = "";
    restored.value = undefined;
    timeline.value = { rows: [] };
    unread.value = false;
  }
  async function restore(id: string, reading: Reading) {
    reset();
    displayed = id;
    // Each visit gets a new identity, including A -> B -> A.
    const visit = { ...reading };
    restored.value = visit;
    unread.value = !!reading.unread;
    await nextTick();
    if (restored.value !== visit) return;
    if (
      reading.position?.message &&
      historyList.value?.reveal(reading.position.message)
    )
      await nextTick();
    if (restored.value !== visit) return;
    if (main.value && reading.position)
      restorePosition(main.value, reading.position);
    else await jump(true);
  }
  async function show(
    next: Timeline,
    mode: "first" | "refresh" | "older" | "demo",
    id: string,
  ) {
    const follow = mode === "first" || (mode === "refresh" && nearEnd());
    const saved = !follow && main.value ? position(main.value) : undefined;
    const last = chat.value.at(-1);
    displayed = id;
    if (id) sessions.remember(id, next);
    restored.value = undefined;
    timeline.value = next;
    const fresh = chat.value.at(-1);
    if (
      mode === "refresh" &&
      !follow &&
      (last?.key !== fresh?.key || last?.text !== fresh?.text)
    )
      unread.value = true;
    await nextTick();
    if (timeline.value !== next) return;
    if (saved?.message && historyList.value?.reveal(saved.message))
      await nextTick();
    if (timeline.value !== next) return;
    if (mode === "demo") await jump(false);
    else if (follow || (mode === "refresh" && !saved)) await jump(true);
    else if (saved && main.value) restorePosition(main.value, saved);
  }
  return {
    main,
    historyList,
    nearEnd,
    timeline,
    screen,
    sessions,
    restored,
    restore,
    bookmark,
    chat,
    unread,
    show,
    jump,
    scrolled,
    reset,
  };
}
