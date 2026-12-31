<script setup lang="ts">
import { computed, ref } from "vue";
import {
  Archive,
  ArchiveRestore,
  GitFork,
  ListPlus,
  Pencil,
  X,
} from "lucide-vue-next";
import type { Thread } from "./demo";
import { title, type Change } from "./directory";
const props = defineProps<{
  thread: Thread;
  host: string;
  busy: boolean;
  blocked: boolean;
  canFork: boolean;
  error: string;
}>();
const emit = defineEmits<{
  close: [];
  queue: [];
  fork: [];
  apply: [change: Change];
}>();
const name = ref(props.thread.name || title(props.thread).slice(0, 256));
const kind = ref<Change["kind"] | undefined>(
  props.thread.archived ? "restore" : undefined,
);
const valid = computed(
  () =>
    !props.blocked &&
    !props.busy &&
    (kind.value !== "rename" ||
      (!!name.value.trim() && name.value.trim() !== props.thread.name)),
);
function submit() {
  if (!valid.value || !kind.value) return;
  emit(
    "apply",
    kind.value === "rename"
      ? { kind: "rename", name: name.value.trim(), previous: props.thread.name }
      : { kind: kind.value },
  );
}
</script>
<template>
  <form @submit.prevent="submit">
    <div class="heading" id="manageTitle">
      {{
        kind === "rename"
          ? "重命名会话"
          : kind === "archive"
            ? "归档会话？"
            : kind === "restore"
              ? "恢复会话？"
              : "管理会话"
      }}
      <button
        type="button"
        aria-label="关闭会话操作"
        :disabled="busy"
        @click="emit('close')"
      >
        <X />
      </button>
    </div>
    <div class="identity">
      <strong>{{ title(thread) }}</strong>
      {{ host }} · {{ thread.cwd || "未分组" }}
    </div>
    <button
      v-if="canFork && !thread.archived && !kind"
      class="option"
      type="button"
      @click="emit('fork')"
    >
      <GitFork />创建会话分支
    </button>
    <button
      v-if="!thread.archived && !kind"
      class="option"
      type="button"
      @click="emit('queue')"
    >
      <ListPlus />消息队列
    </button>
    <p v-if="blocked" role="status">
      会话正在运行、跟踪中或还有待核对消息。请先处理当前任务，再刷新会话。
    </p>
    <template v-else-if="!kind">
      <button class="option" type="button" @click="kind = 'rename'">
        <Pencil />重命名
      </button>
      <button class="option" type="button" @click="kind = 'archive'">
        <Archive />归档会话
      </button>
    </template>
    <template v-else>
      <label v-if="kind === 'rename'"
        >新名称<input v-model="name" :disabled="busy" maxlength="256" required
      /></label>
      <p v-else>
        {{
          kind === "archive"
            ? "会话将移到「归档」，历史记录会保留。恢复后可继续发送消息。"
            : "会话将移回最近会话列表。"
        }}
      </p>
      <div class="choices">
        <button type="button" :disabled="busy" @click="emit('close')">
          取消
        </button>
        <button class="primary" :disabled="!valid" type="submit">
          <ArchiveRestore v-if="kind === 'restore'" />{{
            busy
              ? "正在处理…"
              : kind === "rename"
                ? "保存名称"
                : kind === "archive"
                  ? "确认归档"
                  : "确认恢复"
          }}
        </button>
      </div>
    </template>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </form>
</template>
<style scoped>
.identity {
  font-size: 12px;
  color: #587469;
  margin: 12px 0;
  overflow-wrap: anywhere;
}
.identity strong {
  color: #192f2b;
  font-size: 15px;
  white-space: normal;
  max-height: 5em;
}
.option {
  width: 100%;
  padding: 12px;
  color: #155c51;
}
</style>
