<script setup lang="ts">
import { ref, onMounted } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { phrases } from "./tools";
import { literal } from "./project";
const props = defineProps<{
  profile: string;
  persistent: boolean;
  memory: string[];
}>();
const emit = defineEmits<{
  insert: [value: string];
  save: [values: string[]];
  busy: [value: boolean];
}>();
const values = ref<string[]>(props.memory),
  index = ref(-1),
  text = ref(""),
  pending = ref(false),
  error = ref(""),
  ready = ref(!props.persistent);
const access = (write: boolean, items?: string[]) =>
  invoke("local_data", {
    profile: props.profile,
    kind: "phrases",
    write,
    value: items?.length ? { version: 1, profile: props.profile, items } : null,
  });
onMounted(async () => {
  if (!props.persistent) return;
  try {
    values.value = phrases(await access(false), props.profile);
    ready.value = true;
  } catch (e) {
    error.value = String(e);
  }
});
function edit(i: number) {
  index.value = i;
  text.value = values.value[i] ?? "";
}
async function save(remove = false) {
  if (pending.value || !ready.value) return;
  const next = values.value.slice();
  if (remove) next.splice(index.value, 1);
  else if (
    text.value.trim() &&
    !next.some((s, i) => s === text.value && i !== index.value)
  )
    next[index.value < 0 ? next.length : index.value] = text.value;
  else {
    error.value = "短语为空或重复";
    return;
  }
  pending.value = true;
  emit("busy", true);
  error.value = "";
  try {
    if (props.persistent) await access(true, next);
    else emit("save", next);
    values.value = next;
    edit(-1);
  } catch (e) {
    error.value = String(e);
  } finally {
    pending.value = false;
    emit("busy", false);
  }
}
</script>
<template>
  <p>
    {{
      persistent ? "保存到本机当前配对的加密存储。" : "仅在此次连接期间保留。"
    }}点击短语插入光标位置。
  </p>
  <p v-if="error" class="error">{{ error }}</p>
  <template v-if="ready">
    <form @submit.prevent="save()">
      <label
        >{{ index < 0 ? "新增短语" : "编辑短语"
        }}<textarea v-model="text" maxlength="2000" :disabled="pending" />
      </label>
      <div class="choices">
        <button
          v-if="index >= 0"
          type="button"
          :disabled="pending"
          @click="save(true)"
        >
          删除短语
        </button>
        <button
          v-if="index >= 0"
          type="button"
          :disabled="pending"
          @click="edit(-1)"
        >
          取消编辑
        </button>
        <button
          class="primary"
          :disabled="
            pending || !text.trim() || (index < 0 && values.length >= 64)
          "
        >
          保存短语
        </button>
      </div>
    </form>
    <p v-if="values.length >= 64">已达 64 条上限</p>
    <div class="phrase" v-for="(value, i) in values" :key="i">
      <button :disabled="pending" @click="emit('insert', value)">
        {{ literal(value) }}
      </button>
      <button :disabled="pending" @click="edit(i)">编辑</button>
    </div>
  </template>
</template>
<style scoped>
.phrase {
  display: flex;
  border-top: 1px solid #e1e9e5;
}
.phrase button:first-child {
  flex: 1;
  justify-content: flex-start;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  text-align: left;
  min-width: 0;
}
</style>
