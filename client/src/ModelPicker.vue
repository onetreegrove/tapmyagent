<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { Check, RefreshCw, X } from "lucide-vue-next";
import type { ModelSelection } from "./useTurn";

type Model = {
  model: string;
  name: string;
  isDefault: boolean;
  efforts: string[];
};
const props = defineProps<{
  profile: string;
  engine: string;
  enabled: boolean;
  selection?: ModelSelection;
  desktopModel?: string | null;
}>();
const emit = defineEmits<{
  apply: [ModelSelection | undefined];
  cancel: [];
  revoke: [string];
}>();
const agy = props.engine === "agy";
const models = ref<Model[]>([]);
const loading = ref(false),
  error = ref(""),
  query = ref("");
const id = ref(props.selection?.model ?? ""),
  effort = ref(props.selection?.effort ?? "");
// Older AGY gateways expose desktop.models but return an empty model/list.
const aliases = ["flash_lite", "flash", "pro"].map((model) => ({
  model,
  name: model,
  isDefault: false,
  efforts: [],
}));
const choices = computed(() =>
  agy && !models.value.length && !loading.value ? aliases : models.value,
);
const filtered = computed(() =>
  choices.value.filter((m) =>
    (m.name + " " + m.model)
      .toLowerCase()
      .includes(query.value.trim().toLowerCase()),
  ),
);
const selected = computed(() =>
  choices.value.find((m) => m.model === id.value),
);
const valid = computed(
  () =>
    !id.value ||
    (props.enabled &&
      (agy
        ? /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/.test(id.value)
        : !!selected.value &&
          (!effort.value || selected.value.efforts.includes(effort.value)))),
);
function choose(model: string) {
  if (model !== id.value) effort.value = "";
  id.value = model;
}
function apply() {
  if (valid.value)
    emit(
      "apply",
      id.value
        ? {
            model: id.value,
            ...(!agy && effort.value ? { effort: effort.value } : {}),
          }
        : undefined,
    );
}
async function load() {
  loading.value = true;
  models.value = [];
  error.value = "";
  try {
    models.value = await invoke<Model[]>("list_models", {
      profile: props.profile,
      engine: props.engine,
    });
  } catch (e) {
    const reason = e as { kind?: string; message?: string };
    if (reason.kind === "revoked")
      emit("revoke", reason.message ?? "设备授权已失效");
    else error.value = reason.message ?? "无法读取模型目录";
  } finally {
    loading.value = false;
  }
}
onMounted(() => {
  if (props.enabled) void load();
});
</script>
<template>
  <div class="heading">
    <span id="model-title">{{ agy ? "AGY" : "Codex" }} · 下一条消息</span>
    <button aria-label="关闭" @click="emit('cancel')"><X /></button>
  </div>
  <p v-if="agy && desktopModel" class="hint">
    桌面上次回报 · {{ desktopModel }}
  </p>
  <button class="option" :aria-pressed="!id" @click="choose('')">
    {{ agy ? "桌面默认" : "沿用会话" }}<Check v-if="!id" />
  </button>
  <template v-if="enabled">
    <div class="filter">
      <input
        type="search"
        aria-label="搜索模型"
        placeholder="搜索名称或模型 ID"
        v-model="query"
      />
      <button aria-label="重新加载模型" :disabled="loading" @click="load">
        <RefreshCw />
      </button>
    </div>
    <div class="results">
      <div v-if="loading" role="status">正在读取模型…</div>
      <template v-else>
        <div v-if="error" role="alert">{{ error }}</div>
        <div v-if="agy && !models.length" class="hint">
          未获取到目录，可选桌面别名或填写模型 ID。
        </div>
        <div v-if="!filtered.length && !error" class="hint">
          {{ choices.length ? "没有匹配的模型" : "没有可选模型" }}
        </div>
        <button
          v-for="m in filtered"
          :key="m.model"
          class="option"
          :data-model="m.model"
          :aria-pressed="m.model === id"
          @click="choose(m.model)"
        >
          <span
            >{{ m.name }}<em v-if="m.isDefault">目录默认</em
            ><span v-if="m.model !== m.name" class="hint">{{
              m.model
            }}</span></span
          >
          <Check v-if="m.model === id" />
        </button>
      </template>
    </div>
    <label v-if="agy"
      >模型 ID 或别名<input
        :value="id"
        @input="choose(($event.target as HTMLInputElement).value)"
        autocapitalize="off"
        autocomplete="off"
        :spellcheck="false"
        placeholder="留空使用桌面默认"
    /></label>
    <label v-else-if="selected?.efforts.length"
      >推理强度
      <select v-model="effort">
        <option value="">不指定</option>
        <option v-for="e in selected.efforts" :key="e" :value="e">
          {{ e }}
        </option>
      </select>
    </label>
    <div v-if="!valid && !loading" role="alert">
      {{
        agy
          ? "请填写有效的模型 ID，最多 128 个字符"
          : "模型或推理强度已不可用，请重新选择"
      }}
    </div>
  </template>
  <p v-else>当前无法指定模型，请先恢复默认。</p>
  <div class="actions">
    <span>{{ id || "不指定模型" }}</span><button
      class="primary"
      :disabled="!valid"
      @click="apply"
    >
      应用
    </button>
  </div>
</template>
<style scoped>
button {
  min-height: 44px;
}
.heading > span,
.option > span,
.actions > span {
  font: inherit;
  color: inherit;
  margin: 0;
}
.option span,
.actions > span {
  white-space: normal;
  overflow-wrap: anywhere;
}
.option,
.actions {
  justify-content: space-between;
}
.option {
  width: 100%;
  padding: 8px 12px;
}
.option[aria-pressed="true"] {
  background: #e1f2ec;
  color: #155c51;
  font-weight: 600;
}
.hint,
em {
  display: block;
  color: #617570;
  font-size: 12px;
  font-style: normal;
  font-weight: 400;
}
em {
  display: inline;
  margin-left: 8px;
}
.filter,
.actions,
label {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
}
.filter button {
  min-width: 44px;
  justify-content: center;
}
input,
select {
  border-radius: 10px;
  border: 1px solid #cedbd8;
  font: inherit;
  min-height: 44px;
  background: white;
  color: inherit;
  min-width: 0;
  flex: 1;
  padding: 6px 10px;
}
.results {
  max-height: min(35vh, 310px);
  overflow-y: auto;
  margin-top: 8px;
  overscroll-behavior: contain;
}
.results > div {
  padding: 10px;
}
.actions {
  padding-top: 12px;
  border-top: 1px solid #e1e9e6;
  color: #155c51;
}
.actions button {
  flex: none;
  padding: 8px 22px;
}
[role="alert"] {
  color: #a5492d;
}
</style>
