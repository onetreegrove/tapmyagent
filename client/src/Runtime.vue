<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { literal } from "./project";
import type { Activity } from "./runtime";
import type { Thread } from "./demo";
import type { Goal } from "./tools";
type Turn = { id: string; status: string; items: Activity[] };
type Agent = Thread & { parent: boolean };
type Process = {
  process: string;
  id: string;
  command: string;
  cwd: string;
  pid?: number;
  cpu?: number;
  rss?: number;
};
type List<T> = { rows: T[]; partial: boolean };
type Page = {
  turns: Turn[];
  partial: boolean;
  cursor?: string;
  phase?: string;
};
const props = defineProps<{
  profile: string;
  engine: string;
  thread: string;
  cwd: string;
  showGoal: boolean;
  activity: Activity[];
  running: boolean;
}>();
const emit = defineEmits<{
  revoke: [message: string];
  navigate: [thread: Thread];
}>();
const turns = ref<Turn[]>([]),
  agents = ref<Agent[]>([]),
  terminals = ref<Process[]>([]),
  goal = ref<Goal | null>(),
  phase = ref(""),
  partial = ref(false),
  cursor = ref<string>(),
  busy = ref(false),
  errors = ref<string[]>([]);
const seen = new Set<string>();
const labels: Record<string, string> = {
  active: "运行中",
  idle: "空闲",
  notLoaded: "未加载",
  completed: "完成",
  failed: "失败",
  interrupted: "已中断",
  inProgress: "进行中",
  paused: "暂停",
  complete: "已达成",
  blocked: "阻塞",
};
const status = (key?: string) => (key ? (labels[key] ?? key) : "");
function read<T>(kind: string, next?: string) {
  return invoke<T>("project_read", {
    profile: props.profile,
    engine: props.engine,
    thread: props.thread,
    request: { kind, cursor: next },
  });
}
let disposed = false,
  timer: number | undefined;
async function load(older = false) {
  if (busy.value || disposed) return;
  busy.value = true;
  errors.value = [];
  const jobs: Promise<void>[] = [];
  function job<T>(name: string, p: Promise<T>, apply: (v: T) => void) {
    jobs.push(
      p
        .then((v) => {
          if (!disposed) apply(v);
        })
        .catch((e) => {
          if (disposed) return;
          if (e?.kind === "revoked") emit("revoke", e.message);
          else errors.value.push(name + "暂不可用");
        }),
    );
  }
  if (!older) {
    seen.clear();
    partial.value = false;
    cursor.value = undefined;
    agents.value = [];
    terminals.value = [];
    goal.value = undefined;
    phase.value = "";
    if (props.showGoal && props.cwd)
      job(
        "目标",
        invoke<Goal | null>("codex_command", {
          profile: props.profile,
          thread: props.thread,
          request: { cwd: props.cwd, action: { kind: "goal" } },
        }),
        (v) => (goal.value = v),
      );
    job("父子任务", read<List<Agent>>("agents"), (v) => {
      agents.value = v.rows;
      partial.value ||= v.partial;
    });
    if (props.engine === "codex")
      job("后台命令", read<List<Process>>("terminals"), (v) => {
        terminals.value = v.rows;
        partial.value ||= v.partial;
      });
  }
  job(
    "执行记录",
    read<Page>("runtime", older ? cursor.value : undefined),
    (v) => {
      phase.value = v.phase ?? "";
      const list = older ? turns.value : [];
      const known = new Set(list.map((t) => t.id));
      turns.value = [...list, ...v.turns.filter((t) => !known.has(t.id))];
      const limit = !!v.cursor && (seen.has(v.cursor) || seen.size >= 19);
      partial.value ||= v.partial || limit;
      cursor.value = limit ? undefined : v.cursor;
      if (cursor.value) seen.add(cursor.value);
    },
  );
  await Promise.all(jobs);
  busy.value = false;
}
onMounted(() => {
  void load();
  timer = window.setInterval(() => {
    if (
      !document.hidden &&
      !errors.value.length &&
      seen.size <= 1 &&
      (props.running ||
        turns.value[0]?.status === "inProgress" ||
        turns.value[0]?.status === "active")
    )
      void load();
  }, 6000);
});
onBeforeUnmount(() => {
  disposed = true;
  window.clearInterval(timer);
});
</script>
<template>
  <div class="status-bar">
    <span>最近轮次在前 · 轮内按执行顺序</span
    ><button :disabled="busy" @click="load()">刷新详情</button>
  </div>
  <p v-if="errors.length" class="error">
    {{ errors.join(" · ") }}，请刷新核对。
  </p>
  <p v-if="partial">仅展示部分记录，请在 Mac 核对完整内容。</p>
  <section v-if="goal">
    <strong>目标 · {{ status(goal.status) }}</strong>
    <p>{{ literal(goal.objective) }}</p>
    {{ goal.tokensUsed }}
    {{ goal.tokenBudget ? "/ " + goal.tokenBudget : "" }} Token
  </section>
  <p v-if="phase">桌面阶段 · {{ literal(phase) }}</p>
  <section v-if="agents.length">
    <strong>关联任务</strong>
    <button
      class="option"
      v-for="agent in agents"
      :key="agent.id"
      @click="emit('navigate', agent)"
    >
      {{ agent.parent ? "父会话" : "子代理" }} · {{ agent.name }} ·
      {{ status(agent.status?.type) }}
    </button>
  </section>
  <section v-if="terminals.length">
    <strong>后台命令</strong>
    <details v-for="proc in terminals" :key="proc.id + proc.process">
      <summary>{{ literal(proc.command) }}</summary>
      <pre
        >{{ literal(proc.cwd) }} · {{ proc.process }}
PID {{ proc.pid ?? "未知" }} · CPU {{ proc.cpu ?? "—" }}% · 内存 {{
          proc.rss ?? "—"
        }} KiB</pre>
    </details>
  </section>
  <section v-if="activity.length">
    <strong>本轮实时事件</strong>
    <details v-for="(a, i) in activity" :key="i">
      <summary>
        {{ a.title }} · {{ a.process || status(a.status) }} ·
        {{ literal(a.detail).slice(0, 72) }}
      </summary>
      <pre>{{ literal(a.detail) }}</pre>
    </details>
  </section>
  <section v-for="t in turns" :key="t.id">
    <strong>{{ t.id }} · {{ status(t.status) }}</strong>
    <details v-for="(a, i) in t.items" :key="a.id || i">
      <summary>
        {{ a.title }} {{ status(a.status) }} ·
        {{ literal(a.detail).slice(0, 72) }}
      </summary>
      <pre>{{ literal(a.detail) }}</pre>
    </details>
    <p v-if="!t.items.length">无可展示的执行记录</p>
  </section>
  <p v-if="busy">读取中…</p>
  <button v-else-if="cursor" class="more" @click="load(true)">
    更早的执行记录
  </button>
</template>
<style scoped>
section {
  display: block;
  overflow-wrap: anywhere;
  padding: 14px 0;
  border-top: 1px solid #dae4df;
  font-size: 14px;
}
.status-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: #52766e;
  font-size: 13px;
}
summary {
  cursor: pointer;
  padding: 10px 0;
  white-space: pre-wrap;
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  user-select: text;
  padding: 10px;
  background: #f2f6f5;
}
</style>
