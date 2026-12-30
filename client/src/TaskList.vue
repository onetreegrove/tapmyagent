<script setup lang="ts">
import { computed, ref } from "vue";
import {
  X,
  RefreshCw,
  ChevronRight,
  Inbox,
  CirclePlay,
  ShieldCheck,
  MessageCircleQuestion,
  CircleHelp,
} from "lucide-vue-next";
import { attention, taskKey, type Task } from "./useTasks";

const props = defineProps<{
  tasks: Task[];
  loading: boolean;
  busy: boolean;
  issues: string[];
  operator: boolean;
  error: string;
}>();
defineEmits<{
  close: [];
  refresh: [];
  pause: [id: string];
  select: [task: Task, inputOnly?: boolean];
}>();
const filters = ["全部", "审批", "输入", "运行中", "待核对"] as const;
const filter = ref<(typeof filters)[number]>("全部");
function matches(t: Task, f: typeof filter.value) {
  if (f === "审批") return t.approval;
  if (f === "输入") return t.input;
  if (f === "待核对") return t.check;
  return f === "全部" || !attention(t);
}
const groups = computed(() => {
  const rows = props.tasks.filter((t) => matches(t, filter.value));
  return [
    { label: "待处理", rows: rows.filter(attention) },
    { label: "运行中", rows: rows.filter((t) => !attention(t)) },
  ].filter((g) => g.rows.length);
});
</script>
<template>
  <div class="heading">
    <div id="task-title">
      任务列表 <small>{{ tasks.length }}</small>
    </div>
    <button
      aria-label="刷新任务"
      :disabled="loading || busy"
      @click="$emit('refresh')"
    >
      <RefreshCw :class="{ spin: loading }" />
    </button>
    <button aria-label="关闭任务列表" :disabled="busy" @click="$emit('close')">
      <X />
    </button>
  </div>
  <div class="filters">
    <button
      v-for="f in filters"
      :key="f"
      :aria-pressed="filter === f"
      @click="filter = f"
    >
      {{ f }}
    </button>
  </div>
  <p v-if="!operator">只读设备可查看正在运行的 AGY 会话。</p>
  <p v-for="issue in issues" :key="issue" class="issue" role="status">
    {{ issue }}
  </p>
  <p v-if="error" role="alert" class="issue">{{ error }}</p>
  <div class="task-rows" :aria-busy="loading">
    <div v-for="g in groups" :key="g.label">
      <div class="caption">{{ g.label }} · {{ g.rows.length }}</div>
      <div v-for="t in g.rows" :key="taskKey(t)" class="task-line">
        <button
          class="task-row"
          :disabled="busy"
          :class="{ attention: attention(t) }"
          @click="
            $emit(
              'select',
              t,
              filter === '输入' ? true : filter === '审批' ? false : undefined,
            )
          "
        >
          <component
            class="kind"
            :is="
              t.check
                ? CircleHelp
                : t.approval
                  ? ShieldCheck
                  : t.input
                    ? MessageCircleQuestion
                    : CirclePlay
            "
          />
          <div class="details">
            <strong>{{
              t.thread.name || t.thread.preview || t.thread.id
            }}</strong>
            <span
              >{{ t.engine === "agy" ? "AGY" : "Codex" }} ·
              {{
                t.thread.cwd?.split(/[\\/]/).filter(Boolean).pop() || "未分组"
              }}</span
            >
            <div class="types">
              <em v-if="t.approval">待审批</em>
              <em v-if="t.input">待输入</em>
              <em v-if="t.check">待核对</em>
              <em v-if="t.requests > 1">{{ t.requests }} 项请求</em>
              <em v-if="t.attached">跟踪中</em>
              <em v-else-if="!attention(t)">{{
                operator ? "查看本轮" : "只读"
              }}</em>
            </div>
          </div>
          <ChevronRight v-if="!t.attached" />
        </button>
        <button
          v-if="t.attached"
          class="pause-task"
          :disabled="busy"
          :aria-label="'暂停跟踪 ' + (t.thread.name || t.thread.id)"
          @click="$emit('pause', taskKey(t))"
        >
          暂停跟踪
        </button>
      </div>
    </div>
    <div v-if="!groups.length" class="empty" role="status">
      <Inbox />{{
        loading
          ? "正在刷新任务…"
          : issues.length
            ? "暂无可确认的任务"
            : filter === "全部"
              ? "当前没有待处理或运行中的任务"
              : "此分类暂无任务"
      }}
    </div>
  </div>
  <p v-if="operator && tasks.length">
    点选会话查看本轮。审批和输入需在原会话确认。
  </p>
</template>
<style scoped>
.heading > div {
  margin-right: auto;
}
.heading small {
  vertical-align: middle;
  font-size: 12px;
}
.filters {
  display: flex;
  gap: 3px;
  background: #edf2ef;
  padding: 4px;
  border-radius: 12px;
  margin: 10px 0;
}
.filters button {
  flex: 1;
  justify-content: center;
  white-space: nowrap;
  min-height: 36px;
  padding: 4px;
  font-size: 13px;
}
.filters button[aria-pressed="true"] {
  color: #125746;
  background: white;
  box-shadow: 0 1px 3px #0d23161a;
  font-weight: 600;
}
.task-rows {
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
}
.task-row {
  width: 100%;
  min-height: 72px;
  gap: 12px;
  padding: 12px 8px;
  flex: 1;
}
.task-line {
  display: flex;
  align-items: center;
  border-bottom: 1px solid #ebefed;
}
.pause-task {
  color: #155c51;
  min-height: 44px;
  font-size: 13px;
  flex: none;
}
.details {
  min-width: 0;
  flex: 1;
}
.types {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
em {
  font-style: normal;
  font-size: 12px;
  background: #e7f4ee;
  color: #155c51;
  border-radius: 6px;
  padding: 1px 6px;
}
.attention em:first-child {
  color: #91460a;
  background: #fff0d9;
}
.kind {
  color: #155c51;
  width: 21px;
  height: 21px;
}
.attention .kind {
  color: #a75e13;
}
.empty {
  display: grid;
  justify-items: center;
  gap: 12px;
  color: #59716b;
  padding: 42px 6px;
}
.empty svg {
  width: 32px;
  height: 32px;
}
p {
  margin: 10px 0 0;
}
.issue {
  color: #954715;
}
</style>
