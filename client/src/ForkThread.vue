<script setup lang="ts">
import { computed, ref, onMounted, watch } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { GitFork, X } from "lucide-vue-next";
import type { Thread } from "./demo";
import { title } from "./directory";
import { type ForkPoint, branchPosition } from "./fork";
import { decode, type Page, type Turn, type Timeline } from "./timeline";

const props = defineProps<{
  profile: string;
  source: Thread;
  points: ForkPoint[];
  initial?: string;
  latest: boolean;
  more: boolean;
  older: () => Promise<void>;
}>();
const emit = defineEmits<{
  "update:busy": [value: boolean];
  close: [];
  revoked: [string];
  created: [thread: Thread, history: Timeline, position: string];
}>();
const busy = ref(false);
watch(busy, (value) => emit("update:busy", value), { flush: "sync" });
const problem = ref("");
const uncertain = ref(false);
const loading = ref(false);
const selected = ref(
  props.initial ?? (props.latest ? "" : props.points[0]?.id),
);
const point = computed(() =>
  selected.value === "" && props.latest
    ? props.points[0]
    : props.points.find((p) => p.id === selected.value),
);
const list = ref<HTMLElement>();
onMounted(() =>
  list.value
    ?.querySelector("input:checked")
    ?.scrollIntoView({ block: "nearest" }),
);

async function loadOlder() {
  if (busy.value || loading.value || uncertain.value) return;
  loading.value = true;
  problem.value = "";
  try {
    await props.older();
  } catch (e) {
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked")
      emit("revoked", failure.message ?? "授权已失效");
    else problem.value = failure?.message || String(e);
  } finally {
    loading.value = false;
  }
}

async function submit() {
  const target = point.value;
  if (!target || busy.value || loading.value || uncertain.value) return;
  busy.value = true;
  problem.value = "";
  const latest = selected.value === "";
  try {
    const result = await invoke<{ thread: Thread; page: Page<Turn> }>(
      "fork_thread",
      {
        profile: props.profile,
        thread: props.source.id,
        request: { latest, through: target.id },
      },
    );
    emit(
      "created",
      result.thread,
      decode(result.page),
      branchPosition(target, latest),
    );
  } catch (e) {
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked")
      emit("revoked", failure.message ?? "授权已失效");
    else {
      uncertain.value = !failure?.kind || failure.kind === "unknown";
      problem.value = failure?.message || "未确认分支，请刷新会话列表核对。";
    }
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <div id="forkTitle" class="heading">
      创建会话分支
      <button
        type="button"
        aria-label="关闭分支窗口"
        :disabled="busy"
        @click="emit('close')"
      >
        <X />
      </button>
    </div>
    <strong class="source">{{ title(source) }}</strong>
    <p>分支包含所选轮次及之前的历史。原会话和草稿会保留。</p>
    <div class="points" ref="list" role="radiogroup" aria-label="分支位置">
      <label v-if="latest">
        <input
          type="radio"
          name="point"
          value=""
          v-model="selected"
          :disabled="busy || uncertain"
        />
        <span><strong>完整会话</strong>从最新状态继续</span>
      </label>
      <p v-else>当前只能选择已结束的轮次。</p>
      <label v-for="p in points" :key="p.id">
        <input
          type="radio"
          name="point"
          :value="p.id"
          v-model="selected"
          :disabled="busy || uncertain"
        />
        <span
          ><strong>{{ p.label }}</strong
          >截至{{ p.position
          }}{{ p.attachments ? " · " + p.attachments + " 个附件" : "" }}</span
        >
      </label>
      <button
        class="more"
        type="button"
        v-if="more"
        :disabled="busy || loading || uncertain"
        @click="loadOlder"
      >
        {{ loading ? "正在加载…" : "加载更早的轮次" }}
      </button>
      <p v-if="!points.length && !more">暂无可选轮次</p>
    </div>
    <div v-if="problem" class="error" role="alert">{{ problem }}</div>
    <div class="choices">
      <button type="button" :disabled="busy" @click="emit('close')">
        {{ uncertain ? "关闭" : "取消" }}
      </button>
      <button
        class="primary"
        type="submit"
        :disabled="busy || loading || uncertain || !point"
      >
        <GitFork />{{ busy ? "正在创建…" : "创建并打开" }}
      </button>
    </div>
  </form>
</template>
<style scoped>
.source {
  margin-top: 12px;
}
p {
  margin: 6px 0 12px;
}
.points {
  max-height: min(44dvh, 320px);
  overflow: auto;
  overscroll-behavior: contain;
}
label {
  display: flex;
  align-items: center;
  gap: 12px;
  cursor: pointer;
  border: 1px solid #dde6e1;
  border-radius: 12px;
  padding: 10px 12px;
  margin-bottom: 6px;
}
label:last-child {
  margin-bottom: 0;
}
label:has(input:checked) {
  background: #e7f4ee;
  border-color: #518777;
}
input {
  width: 17px;
  height: 17px;
  flex: none;
  accent-color: #155c51;
  margin: 0;
}
span {
  min-width: 0;
  font-size: 12px;
  color: #547369;
}
span strong {
  color: #192f2b;
  font-size: 14px;
  white-space: normal;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.choices {
  display: flex;
  gap: 12px;
  margin-top: 14px;
}
</style>
