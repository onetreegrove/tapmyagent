<script setup lang="ts">
import { ref, computed } from "vue";
import type { useLocal, Copy } from "./local";
import MessageBody from "./MessageBody.vue";
const props = defineProps<{
  local: ReturnType<typeof useLocal>;
  operator: boolean;
  busy: boolean;
}>();
const { draftsEnabled, readingEnabled, copies, saving, problems, toggle } =
  props.local;
const selected = ref<Copy>();
const current = computed(() =>
  copies.value.find(
    (c) =>
      c.thread === selected.value?.thread && c.engine === selected.value.engine,
  ),
);
const stamp = (time: number) => new Date(time).toLocaleString();
</script>
<template>
  <div class="settings">
    <label v-if="operator"
      ><input
        type="checkbox"
        :checked="draftsEnabled"
        :disabled="busy || saving || (!!problems.drafts && !draftsEnabled)"
        @change="toggle('drafts', !draftsEnabled)"
      />加密保存草稿和模型选择</label
    >
    <label
      ><input
        type="checkbox"
        :checked="readingEnabled"
        :disabled="busy || saving || (!!problems.reading && !readingEnabled)"
        @change="toggle('reading', !readingEnabled)"
      />加密保存离线阅读副本</label
    >
    <small
      >只保存在本机。关闭即清除对应磁盘记录，当前输入仍留在内存。阅读副本最多 20
      个会话，共 1 MiB。</small
    >
    <div v-for="kind in ['drafts', 'reading'] as const" :key="kind">
      <p class="error" v-if="problems[kind]">
        {{ kind === "drafts" ? "草稿" : "阅读副本" }} · {{ problems[kind] }}
        <button
          type="button"
          :disabled="saving || busy"
          @click="toggle(kind, false)"
        >
          清除记录
        </button>
      </p>
    </div>
    <small role="status" v-if="saving">正在保存…</small>
    <details v-if="readingEnabled">
      <summary>离线阅读 · {{ copies.length }} 个会话</summary>
      <p v-if="!copies.length">刷新或打开会话后保存最近的文字摘要。</p>
      <template v-if="current">
        <button @click="selected = undefined">返回副本列表</button>
        <strong>{{ current.title }}</strong>
        <small>离线副本 · 只读 · 最后同步 {{ stamp(current.time) }}</small>
        <article v-for="(m, i) in current.messages" :key="i">
          <b>{{ m.user ? "我" : current.engine }}</b
          ><MessageBody :text="m.text" />
        </article>
      </template>
      <template v-else>
        <button
          v-for="c in copies"
          :key="c.engine + ':' + c.thread"
          class="copy-row"
          @click="selected = c"
        >
          <span>{{ c.engine }} · {{ c.title }}</span
          ><small>{{ stamp(c.time) }}</small>
        </button>
      </template>
    </details>
  </div>
</template>
<style scoped>
.settings {
  margin-block: 12px;
  overflow-wrap: anywhere;
}
label {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 42px;
}
input {
  width: 18px;
  height: 18px;
  accent-color: #155c51;
}
small {
  display: block;
  color: #576a66;
  line-height: 1.5;
}
summary {
  padding: 12px 0;
  color: #155c51;
  cursor: pointer;
}
details {
  max-height: 45dvh;
  overflow: auto;
}
.copy-row {
  display: block;
  text-align: left;
  border-top: 1px solid #dde6e1;
  padding: 10px;
  width: 100%;
}
article {
  margin-top: 14px;
  font-size: 14px;
}
</style>
