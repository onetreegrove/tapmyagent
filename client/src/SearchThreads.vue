<script setup lang="ts">
import { Channel, invoke } from "@tauri-apps/api/core";
import { ref, onBeforeUnmount } from "vue";
import { Search, X } from "lucide-vue-next";
import type { Hit } from "./directory";
import type { Engine } from "./demo";
const props = defineProps<{
  profile: string;
  engines: Engine[];
  engine: string;
  initial: string;
  archived: boolean;
  busy: boolean;
  error: string;
}>();
const emit = defineEmits<{
  close: [];
  select: [hit: Hit];
  revoked: [message: string];
}>();
const term = ref(props.initial),
  all = ref(false),
  body = ref(false),
  running = ref(false);
const active = ref(""),
  problem = ref(""),
  progress = ref<Record<string, string>>({}),
  hits = ref<Hit[]>([]);
type Batch = {
  engine: string;
  problem?: string;
  hits: Hit[];
  checked: number;
  total: number;
  skipped: number;
};
let lastKey = "";
function stop() {
  lastKey = "";
  const key = active.value;
  if (!key) return;
  active.value = "";
  void invoke("stop_search", { key }).catch(() => {});
}
function reset() {
  stop();
  hits.value = [];
  progress.value = {};
  problem.value = "";
}
onBeforeUnmount(stop);
async function search() {
  if (props.busy || active.value || (!term.value.trim() && body.value)) return;
  reset();
  const engines = props.engines
    .filter((e) => all.value || e.id === props.engine)
    .map((e) => e.id);
  const key = crypto.getRandomValues(new Uint32Array(4)).join("-");
  active.value = lastKey = key;
  const events = new Channel<Batch>();
  for (const id of engines) progress.value[id] = "搜索中…";
  events.onmessage = (batch) => {
    if (lastKey !== key) return;
    progress.value[batch.engine] =
      batch.problem ||
      batch.checked +
        "/" +
        batch.total +
        (batch.skipped ? " · 跳过 " + batch.skipped : "");
    for (const row of batch.hits ?? [])
      hits.value.push({ ...row, engine: batch.engine });
  };
  try {
    await invoke("search_threads", {
      profile: props.profile,
      request: {
        key,
        engines,
        query: term.value.trim(),
        text: body.value,
        running: running.value,
        archived: props.archived,
      },
      events,
    });
  } catch (e) {
    if (lastKey !== key) return;
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked")
      emit("revoked", failure.message ?? "授权已失效");
    else problem.value = failure?.message || String(e);
  } finally {
    if (active.value === key) active.value = "";
  }
}
</script>
<template>
  <form @submit.prevent="search">
    <div class="heading" id="searchTitle">
      {{ archived ? "搜索已归档会话" : "搜索会话"
      }}<button type="button" aria-label="关闭搜索" @click="emit('close')">
        <X />
      </button>
    </div>
    <input
      type="search"
      maxlength="256"
      aria-label="搜索关键词"
      :placeholder="body ? '输入提问或公开回复中的文字' : '标题、摘要或项目'"
      v-model="term"
      @input="reset"
      :disabled="busy"
    />
    <div class="filters">
      <label v-if="engines.length > 1"
        ><input type="checkbox" v-model="all" @change="reset" />全部引擎</label
      >
      <label
        ><input type="checkbox" v-model="body" @change="reset" />搜正文</label
      >
      <label v-if="!archived"
        ><input
          type="checkbox"
          v-model="running"
          @change="reset"
        />运行中</label
      >
      <button v-if="active" type="button" @click="stop">停止</button>
      <button
        v-else
        class="primary"
        type="submit"
        :disabled="busy || (body && !term.trim())"
      >
        <Search />搜索
      </button>
    </div>
    <div class="progress" role="status">
      <span v-for="(value, id) in progress" :key="id"
        >{{ id }} · {{ value }}</span
      >
    </div>
    <p v-if="problem || error" class="error" role="alert">
      {{ problem || error }}
    </p>
    <p v-if="busy">正在定位会话…</p>
    <p v-else-if="!active && !hits.length && Object.keys(progress).length">
      没有可显示的匹配结果
    </p>
    <button
      type="button"
      class="hit"
      v-for="hit in hits"
      :key="hit.engine + ':' + hit.id"
      :disabled="busy"
      @click="
        stop();
        emit('select', hit);
      "
    >
      <strong>{{ hit.title }}</strong><span
        >{{ hit.engine }} · {{ hit.project || "未分组" }}</span
      >
      <div v-if="hit.snippet">{{ hit.snippet }}</div>
    </button>
  </form>
</template>
<style scoped>
input[type="search"] {
  margin-top: 14px;
}
.filters,
.filters label {
  display: flex;
  align-items: center;
  gap: 5px;
}
.filters {
  flex-wrap: wrap;
  font-size: 13px;
}
.filters label {
  min-height: 38px;
}
.filters input {
  margin: 0;
  width: 16px;
  height: 16px;
  accent-color: #155c51;
}
.filters button {
  margin-left: auto;
}
.progress {
  margin: 8px 0;
}
.hit {
  display: block;
  width: 100%;
  padding: 12px 6px;
  border-top: 1px solid #e6eeea;
  overflow-wrap: anywhere;
}
.hit div {
  font-size: 13px;
  color: #446059;
  margin-top: 5px;
}
</style>
