<script setup lang="ts">
import { ref, onMounted, computed } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { X, RefreshCw } from "lucide-vue-next";
import { groups } from "./runtime";
import DiffBlock from "./DiffBlock.vue";
import { literal, type Change, type ChangePage } from "./project";
const props = defineProps<{
  profile: string;
  engine: string;
  thread: string;
  title: string;
}>();
const emit = defineEmits<{ close: []; revoke: [string] }>();
const rows = ref<Change[]>([]),
  cursor = ref<string | null>(null),
  busy = ref(false),
  error = ref(""),
  partial = ref(false),
  count = ref(0),
  query = ref("");
const expanded = ref(new Set<Change>());
function toggle(row: Change, event: Event) {
  if ((event.target as HTMLDetailsElement).open) expanded.value.add(row);
  else expanded.value.delete(row);
}
const seen = new Set<string>();
const filtered = computed(() =>
  rows.value.filter((row) =>
    [row.path, row.destination]
      .join(" ")
      .toLowerCase()
      .includes(query.value.trim().toLowerCase()),
  ),
);
async function load(reset = false) {
  if (busy.value) return;
  if (reset) {
    seen.clear();
    expanded.value.clear();
    count.value = 0;
    cursor.value = null;
    partial.value = false;
    rows.value = [];
  }
  busy.value = true;
  error.value = "";
  try {
    const page = await invoke<ChangePage>("project_read", {
      profile: props.profile,
      engine: props.engine,
      thread: props.thread,
      request: { kind: "changes", cursor: cursor.value },
    });
    if (page.cursor && seen.has(page.cursor)) {
      error.value = "历史游标重复，请刷新";
      cursor.value = null;
      return;
    }
    if (page.cursor) seen.add(page.cursor);
    count.value += page.count;
    rows.value.push(...page.rows.slice(0, 200 - rows.value.length));
    const limit = rows.value.length >= 200 || seen.size >= 20;
    partial.value ||= page.partial || limit;
    cursor.value = limit ? null : page.cursor;
  } catch (e) {
    const cause = e as { message?: string; kind?: string };
    if (cause.kind === "revoked")
      emit("revoke", cause.message ?? "设备授权已失效");
    else error.value = cause.message ?? "读取失败，请重试";
  } finally {
    busy.value = false;
  }
}
onMounted(() => load());
</script>
<template>
  <div class="heading" id="changes-title">
    会话变更<button aria-label="刷新变更" :disabled="busy" @click="load(true)">
      <RefreshCw /></button
    ><button aria-label="关闭" @click="emit('close')"><X /></button>
  </div>
  <strong>{{ title }}</strong>
  <p>
    {{
      engine === "agy"
        ? "每个文件最近一次成功写入 · 替换片段或摘要"
        : "已查最近 " + count + " 轮 · 仅显示已完成的文件编辑"
    }}
  </p>
  <input
    v-if="rows.length"
    type="search"
    aria-label="筛选变更"
    placeholder="按文件路径筛选"
    v-model="query"
  />
  <p v-if="partial">部分变更超出显示上限，请在 Mac 核对。</p>
  <section v-for="group in groups(filtered)" :key="group.turn">
    <p class="totals">
      {{ group.turn ? "轮次 " + group.turn : "最近文件" }} ·
      {{ group.files.size }} 个文件 · +{{ group.plus }} −{{ group.minus
      }}{{ group.missing ? " · " + group.missing + " 条仅摘要" : "" }}
    </p>
    <details
      v-for="row in group.rows"
      :key="rows.indexOf(row)"
      @toggle="toggle(row, $event)"
    >
      <summary>
        {{ literal(row.path)
        }}<template v-if="row.destination">
          → {{ literal(row.destination) }}</template
        >
        <div>{{ literal(row.label) }}{{ row.diff ? "" : " · 仅摘要" }}</div>
      </summary>
      <DiffBlock v-if="row.diff && expanded.has(row)" :text="row.diff" />
      <p v-if="!row.diff">没有可展示的差异正文，请在 Mac 核对。</p>
    </details>
  </section>
  <p v-if="!busy && !error && !filtered.length">
    {{ rows.length ? "没有匹配文件" : "已查询范围内没有可展示的变更" }}
  </p>
  <p role="alert" v-if="error">{{ error }}</p>
  <p v-if="busy" role="status">正在读取变更…</p>
  <button v-else-if="cursor || error" class="more" @click="load(!cursor)">
    {{ error ? "重试" : "查看更早轮次" }}
  </button>
</template>
<style scoped>
.totals {
  overflow-wrap: anywhere;
  font-size: 13px;
  color: #155c51;
  font-weight: 600;
}
.heading {
  position: sticky;
  top: -1px;
  background: white;
}
.heading button:first-child {
  margin-left: auto;
}
input {
  width: 100%;
  background: #f2f6f5;
  border-radius: 10px;
  padding: 10px;
  margin-bottom: 12px;
}
details {
  border-top: 1px solid #dce6e2;
}
summary {
  cursor: pointer;
  white-space: pre-wrap;
  padding: 12px 0;
  overflow-wrap: anywhere;
  font: 13px/1.6 monospace;
}
summary div {
  color: #52766e;
  font: 12px/1.6 system-ui;
  padding-left: 15px;
}
[role="alert"] {
  color: #9f321e;
}
</style>
