<script setup lang="ts">
import { nextTick, ref, watch } from "vue";
import { GitFork, Terminal } from "lucide-vue-next";
import MessageBody from "./MessageBody.vue";
import type { Msg } from "./timeline";
import { batch, estimate, windowStart } from "./messageWindow";

const props = defineProps<{
  messages: Msg[];
  name?: string;
  forks: Map<string, string>;
  busy: boolean;
  openFile?: (path: string) => void;
}>();
defineEmits<{ fork: [id?: string] }>();
const list = ref<HTMLElement>();
const heights = new WeakMap<Msg, number>();
const start = ref(windowStart(props.messages.length, props.messages.length));
const mounted = (i: number) => i >= start.value && i < start.value + batch;

watch(
  () => props.messages,
  (items, before) => {
    const first = before[start.value]?.key;
    const index =
      first === undefined ? -1 : items.findIndex((m) => m.key === first);
    const last = Math.max(0, items.length - batch);
    start.value = index < 0 ? last : Math.min(index, last);
  },
);

function move(index: number) {
  const items = props.messages;
  const next = windowStart(items.length, index, start.value);
  if (next === start.value) return false;
  const rows = list.value?.children;
  if (rows) {
    for (
      let i = start.value;
      i < start.value + batch && i < items.length;
      i++
    ) {
      if (i >= next && i < next + batch) continue;
      const height = rows[i]?.getBoundingClientRect().height;
      if (height) heights.set(items[i], height);
    }
  }
  start.value = next;
  return true;
}

function reveal(target: string | boolean) {
  const items = props.messages;
  const index =
    typeof target === "string"
      ? items.findIndex((m) => m.key === target)
      : target
        ? items.length - 1
        : 0;
  return index >= 0 && move(index);
}

function scrolled(view: HTMLElement) {
  const rows = list.value?.children;
  if (!rows || rows.length <= batch) return;
  const top = view.getBoundingClientRect().top;
  let lo = 0,
    hi = rows.length;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    if (rows[mid].getBoundingClientRect().bottom < top) lo = mid + 1;
    else hi = mid;
  }
  const anchor = rows[lo];
  if (!anchor) return;
  const before = anchor.getBoundingClientRect().top;
  if (!move(lo)) return;
  // Estimates above the visible message are replaced by real Markdown.
  // Compensate before paint without changing the user's offset in the row.
  void nextTick(() => {
    if (!anchor.isConnected || rows[lo] !== anchor) return;
    const delta = anchor.getBoundingClientRect().top - before;
    if (Math.abs(delta) >= 0.5) view.scrollTop += delta;
  });
}
defineExpose({ reveal, scrolled });
</script>
<template>
  <div class="history-list" ref="list">
    <article
      v-for="(m, i) in messages"
      :key="m.key"
      :data-message="m.key"
      v-memo="[m, mounted(i), name, forks.get(m.key), busy, openFile]"
      :class="{ mine: m.user, branchable: forks.has(m.key) }"
      :style="
        mounted(i)
          ? undefined
          : { height: (heights.get(m) ?? estimate(m)) + 'px' }
      "
    >
      <template v-if="mounted(i)">
        <button
          v-if="forks.has(m.key)"
          class="branch-here"
          title="从此轮创建分支"
          aria-label="从此轮创建分支"
          :disabled="busy"
          @click="$emit('fork', forks.get(m.key))"
        >
          <GitFork />
        </button>
        <b v-if="!m.user"><Terminal />{{ name }}</b>
        <MessageBody :open-file="openFile" :text="m.text" />
      </template>
    </article>
  </div>
</template>
<style>
.history-list {
  display: contents;
}
.history-list > article {
  display: flow-root;
}
</style>
