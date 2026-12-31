<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { RefreshCw, X, ShieldAlert } from "lucide-vue-next";
import {
  modes,
  label,
  effectiveLabel,
  permissionDetails,
  type Effective,
  type Mode,
  type Permission,
  type Choice,
} from "./permissions";
const props = defineProps<{
  profile: string;
  host: string;
  thread?: string;
  name: string;
  selection?: Permission;
  initial?: Permission;
  remember: boolean;
}>();
const emit = defineEmits<{
  close: [];
  revoke: [message: string];
  apply: [choice: Choice];
  report: [current: Effective | null];
}>();
const selected = ref<Mode | "">(props.selection?.mode ?? "");
const remember = ref(props.remember),
  changeDefault = ref(false),
  confirming = ref(false);
const loading = ref(false),
  problem = ref("");
const allowed = ref<Mode[]>([]);
const current = ref<Effective | null>(null);
const options = computed(
  () =>
    Object.keys(modes).filter((k) =>
      allowed.value.includes(k as Mode),
    ) as Mode[],
);
const valid = computed(
  () =>
    !loading.value &&
    (!selected.value || allowed.value.includes(selected.value)),
);
async function load() {
  if (loading.value) return;
  loading.value = true;
  problem.value = "";
  allowed.value = [];
  current.value = null;
  emit("report", null);
  try {
    const result = await invoke<{
      allowed: Mode[] | null;
      current: Effective | null;
    }>("permission_options", { profile: props.profile, thread: props.thread });
    current.value = result.current;
    emit("report", result.current);
    allowed.value = result.allowed ?? [];
    if (!result.allowed)
      problem.value = "无法读取网关限制，暂时只能沿用服务端设置。";
    else if (!result.allowed.length)
      problem.value = "网关限制了所有预设，只能沿用服务端设置。";
  } catch (e) {
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked")
      emit("revoke", failure.message ?? "授权已失效");
    else problem.value = failure?.message || "无法获取权限设置，请重试。";
  } finally {
    loading.value = false;
  }
}
onMounted(load);
function apply() {
  if (!valid.value) return;
  if (selected.value === "full" && !confirming.value) {
    confirming.value = true;
    return;
  }
  const permission = selected.value
    ? {
        mode: selected.value,
        ...(selected.value === "full" ? { confirmFull: true } : {}),
      }
    : undefined;
  emit("apply", {
    permission,
    remember: !!props.thread && !!permission && remember.value,
    changeDefault: changeDefault.value,
  });
}
</script>
<template>
  <form @submit.prevent="apply">
    <div class="heading" id="permissionTitle">
      权限模式
      <button
        v-if="!confirming"
        type="button"
        aria-label="刷新权限"
        @click="load"
        :disabled="loading"
      >
        <RefreshCw :class="{ spin: loading }" />
      </button>
      <button type="button" aria-label="关闭权限窗口" @click="emit('close')">
        <X />
      </button>
    </div>
    <div class="context">{{ host }} · {{ name }}</div>
    <template v-if="confirming">
      <b class="danger"><ShieldAlert />确认完全放行？</b>
      <p class="danger">
        {{ modes.full[1] }}服务端可能在之后的轮次继续沿用此权限。
      </p>
      <p v-if="remember && thread">本次运行期间将记住此会话的完全放行设置。</p>
      <p v-if="changeDefault" class="danger">
        此网关的新会话也会默认完全放行。
      </p>
    </template>
    <template v-else>
      <div
        v-if="thread"
        class="report"
        :class="{ danger: current?.sandbox === 'dangerFullAccess' }"
      >
        <strong>{{
          loading
            ? "正在核对当前权限…"
            : "当前生效 · " + effectiveLabel(current)
        }}</strong>
        <div v-if="current">
          {{ permissionDetails(current) }}
          <div v-if="current.profile">权限配置 · {{ current.profile }}</div>
          <div v-if="current.network || current.roots">
            {{ current.network ? "允许联网　" : ""
            }}{{ current.roots ? "额外可写目录 " + current.roots + " 个" : "" }}
          </div>
        </div>
      </div>
      <p>
        {{
          thread
            ? "下轮发送时生效，服务端可能继续沿用。选择受限模式并发送才能收回权限。"
            : "创建时生效。首条消息发送前会核对所选权限。"
        }}
      </p>
      <p class="error" role="alert" v-if="problem">{{ problem }}</p>
      <p v-if="!loading && !valid" class="danger">
        先前选择的模式已不可用，请重新选择。
      </p>
      <div
        class="options"
        role="radiogroup"
        aria-label="选择权限模式"
        @change="changeDefault = false"
      >
        <label
          ><input type="radio" name="mode" value="" v-model="selected" />
          <div>
            <b>{{ thread ? "跟随会话" : "服务器默认" }}</b>{{
              thread
                ? "不覆盖当前权限，已生效的授权会保留。"
                : "由服务器决定新会话权限。"
            }}
          </div></label
        >
        <label
          v-for="mode in options"
          :key="mode"
          :class="{ danger: mode === 'full' }"
        >
          <input type="radio" name="mode" :value="mode" v-model="selected" />
          <div>
            <b>{{ modes[mode][0] }}</b>{{ modes[mode][1] }}
          </div>
        </label>
      </div>
      <label v-if="thread && selected"
        ><input type="checkbox" v-model="remember" />记住当前会话设置</label
      >
      <label v-if="selected || initial"
        ><input type="checkbox" v-model="changeDefault" />{{
          selected ? "设为新会话默认值" : "清除新会话默认值"
        }}</label
      >
      <p :class="{ danger: initial?.mode === 'full' }">
        仅本次运行 · 新会话默认值为{{ label(initial, true) }}
      </p>
    </template>
    <div class="choices">
      <button
        type="button"
        @click="confirming ? (confirming = false) : emit('close')"
      >
        {{ confirming ? "返回" : "取消" }}
      </button>
      <button
        type="submit"
        class="primary"
        :class="{ confirm: confirming }"
        :disabled="!valid"
      >
        {{ confirming ? "确认完全放行" : "应用权限" }}
      </button>
    </div>
  </form>
</template>
<style scoped>
.context,
p,
.options,
.report {
  font-size: 12px;
  color: #526c63;
}
.heading button:first-of-type {
  margin-left: auto;
}
.context {
  margin: 6px 0 12px;
  overflow-wrap: anywhere;
}
.report {
  padding: 10px 12px;
  background: #eef6f2;
  border-radius: 10px;
}
.report strong {
  font-size: 14px;
}
p {
  margin: 8px 0;
}
.options {
  overflow: auto;
  overscroll-behavior: contain;
  max-height: min(38dvh, 350px);
  border-block: 1px solid #e0e8e4;
  padding: 4px 0;
}
label {
  display: flex;
  align-items: center;
  gap: 10px;
  cursor: pointer;
  font-size: 13px;
  min-height: 36px;
}
.options label {
  padding: 7px 9px;
  border-radius: 9px;
  font-size: 12px;
}
.options label:has(input:checked) {
  background: #e7f4ee;
}
input {
  padding: 0;
  margin: 0;
  width: 17px;
  height: 17px;
  flex: none;
  accent-color: #155c51;
}
.danger,
.danger b {
  color: #a93624;
}
.confirm {
  background: #a93624;
}
.choices {
  display: flex;
  gap: 14px;
  margin-top: 12px;
}
</style>
