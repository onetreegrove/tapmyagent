<script setup lang="ts">
import { onMounted, onBeforeUnmount, watch, ref } from "vue";
import { ListPlus, RefreshCw, X } from "lucide-vue-next";
import { useQueue, type QueueMemory } from "./queue";
const props = defineProps<{
  profile: string;
  thread: string;
  name: string;
  memory: QueueMemory;
}>();
const emit = defineEmits<{
  close: [];
  revoke: [message: string];
  writing: [value: boolean];
}>();
const draft = defineModel<string>("draft", { required: true });
const {
  invalidate,
  sync,
  entries,
  active,
  problem,
  notice,
  loading,
  writing,
  ready,
  available,
  valid,
  add,
  withdraw,
} = useQueue(props.profile, props.thread, props.memory, draft, (m) =>
  emit("revoke", m),
);
const confirm = ref("");
watch(writing, (v) => emit("writing", v), { flush: "sync" });
function resume() {
  invalidate();
  confirm.value = "";
  if (!document.hidden && navigator.onLine) void sync();
}
let timer: number;
onMounted(() => {
  resume();
  window.addEventListener("online", resume);
  window.addEventListener("offline", resume);
  document.addEventListener("visibilitychange", resume);
  timer = window.setInterval(() => {
    if (
      !document.hidden &&
      navigator.onLine &&
      !confirm.value &&
      ready.value &&
      (active.value || entries.value.length)
    )
      void sync();
  }, 8000);
});
onBeforeUnmount(() => {
  invalidate();
  clearInterval(timer);
  window.removeEventListener("online", resume);
  window.removeEventListener("offline", resume);
  document.removeEventListener("visibilitychange", resume);
});
</script>
<template>
  <form @submit.prevent="add">
    <div class="heading" id="queueTitle">
      消息队列
      <button
        type="button"
        aria-label="同步队列"
        :disabled="writing || loading"
        @click="
          confirm = '';
          sync();
        "
      >
        <RefreshCw :class="{ spin: loading }" />
      </button>
      <button
        type="button"
        aria-label="关闭队列"
        :disabled="writing"
        @click="emit('close')"
      >
        <X />
      </button>
    </div>
    <strong>{{ name }}</strong>
    <p role="status">
      {{
        writing
          ? "正在提交…"
          : loading
            ? "正在同步…"
            : ready
              ? (active ? "当前轮次执行中" : "当前没有运行中的轮次") +
                " · 已入队 " +
                entries.length +
                " 条"
              : "尚未同步，队列操作已暂停"
      }}
    </p>
    <p v-if="problem" class="error" role="alert">{{ problem }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <div v-if="memory.unknown" role="alert" class="unknown">
      {{
        memory.unknown.kind === "add" ? "入队" : "撤回"
      }}结果未知，未自动重试。请核对队列和原会话。
      <div>{{ memory.unknown.text || "含非文本内容" }}</div>
      <button
        type="button"
        :disabled="!ready"
        @click="memory.unknown = undefined"
      >
        已人工核对，清除提示
      </button>
    </div>
    <ol>
      <li v-for="item in entries" :key="item.id">
        <div>{{ item.text ?? "含附件或富文本，仅支持撤回" }}</div>
        <div class="controls">
          <button
            type="button"
            v-if="confirm !== item.id"
            :disabled="!available"
            @click="confirm = item.id"
          >
            撤回
          </button>
          <template v-else>
            <button
              type="button"
              :disabled="!available"
              @click="
                confirm = '';
                withdraw(item);
              "
            >
              确认撤回
            </button>
            <button type="button" @click="confirm = ''">取消</button>
          </template>
          <button
            type="button"
            :disabled="!available || !!draft || !item.text"
            @click="
              confirm = '';
              withdraw(item, true);
            "
          >
            移回输入框
          </button>
        </div>
      </li>
    </ol>
    <label
      >本地草稿<textarea
        :disabled="writing"
        v-model="draft"
        placeholder="输入希望排在本轮之后的消息"
      />
    </label>
    <p v-if="draft && entries.length">请先清空或提交草稿，再移回排队消息。</p>
    <p v-else>仅排队纯文本，沿用服务端权限和模型，不会修改当前轮次。</p>
    <p class="error" v-if="draft.trim() && available && active && !valid">
      请检查文本格式和长度，最多 64 KiB。
    </p>
    <button class="primary" type="submit" :disabled="!valid">
      <ListPlus />加入队列
    </button>
  </form>
</template>
<style scoped>
.heading button:first-child {
  margin-left: auto;
}
p {
  margin: 8px 0;
  font-size: 13px;
}
ol {
  margin: 0 0 12px;
  padding-left: 23px;
  max-height: min(32dvh, 290px);
  overflow: auto;
  overscroll-behavior: contain;
}
li {
  padding: 8px 0;
  border-top: 1px solid #dde6e1;
}
li > div:first-child,
.unknown div {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 110px;
  overflow: auto;
}
.controls {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
  color: #155c51;
  font-size: 13px;
}
.controls button {
  min-height: 38px;
}
.unknown {
  padding: 10px;
  background: #fff2e6;
  border-radius: 8px;
  color: #91391c;
  font-size: 13px;
}
textarea {
  height: 74px;
  margin: 5px 0;
}
.primary {
  margin-left: auto;
}
</style>
