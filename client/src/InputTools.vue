<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { X } from "lucide-vue-next";
import { labels, type Tool, type Goal } from "./tools";
import { literal } from "./project";
import Phrases from "./Phrases.vue";
const props = defineProps<{
  profile: string;
  host: string;
  thread: string;
  cwd: string;
  latest?: string;
  available: Tool[];
  initial?: Tool;
  input: string;
  persistent: boolean;
  memory: string[];
  skills: boolean;
  slash: boolean;
}>();
const emit = defineEmits<{
  close: [];
  done: [];
  save: [values: string[]];
  insert: [value: string];
  busy: [value: boolean];
  revoke: [msg?: string];
}>();
const kind = ref<Tool | "phrases" | undefined>(props.initial);
const pending = ref(false),
  error = ref(""),
  text = ref(props.input),
  active = ref(false),
  confirmed = ref(false);
const goal = ref<Goal | null>(),
  receipt = ref(""),
  sent = ref(false);
const allowed = computed(
  () =>
    !!kind.value &&
    kind.value !== "phrases" &&
    props.available.includes(kind.value),
);
function lock(value: boolean) {
  pending.value = value;
  emit("busy", value);
}
function rpc<T>(action: object) {
  return invoke<T>("codex_command", {
    profile: props.profile,
    thread: props.thread,
    request: { cwd: props.cwd, latest: props.latest, action },
  });
}
function fail(e: unknown) {
  const f = e as { kind?: string; message?: string };
  if (f.kind === "revoked") emit("revoke", f.message);
  error.value = f.message || String(e);
}
async function choose(t: Tool) {
  kind.value = t;
  if (t === "goal" && allowed.value) {
    lock(true);
    try {
      goal.value = await rpc<Goal | null>({ kind: "goal" });
      if (!text.value) text.value = goal.value?.objective ?? "";
      active.value = goal.value?.status === "active";
    } catch (e) {
      fail(e);
    } finally {
      lock(false);
    }
  }
}
onMounted(() => {
  if (props.initial) void choose(props.initial);
});
async function run(clear = false) {
  if (!allowed.value || pending.value || sent.value) return;
  const k = kind.value;
  const input = text.value.trim();
  let action: object;
  switch (k) {
    case "goal":
      if (goal.value === undefined || (!clear && !input)) return;
      action = clear
        ? { kind: "clear", previous: goal.value }
        : {
            kind: "set",
            previous: goal.value,
            objective: input,
            active: active.value,
          };
      break;
    case "review":
      action = { kind: k, instructions: input };
      break;
    case "compact":
      if (input) return;
      action = { kind: k };
      break;
    case "shell":
      if (!confirmed.value || !input) return;
      action = { kind: k, command: input, confirmed: true };
      break;
    default:
      return;
  }
  lock(true);
  error.value = "";
  try {
    const r = await rpc<{
      output?: string;
      status?: string;
      exitCode?: number;
      partial?: boolean;
      turn?: string;
      pending?: boolean;
    }>(action);
    receipt.value =
      k === "goal"
        ? clear
          ? "目标已清除"
          : "目标已更新"
        : k === "shell" && !r.pending
          ? [
              r.status,
              "退出码 " + (r.exitCode ?? "未知"),
              literal(r.output ?? ""),
              r.partial ? "仅展示前 32768 个字符" : "",
            ].join("\n")
          : "已受理，请刷新执行详情核对进度和结果。";
    if (r.turn) receipt.value += "\n轮次 " + r.turn;
    sent.value = true;
    emit("done");
  } catch (e) {
    fail(e);
    sent.value = true;
  } finally {
    lock(false);
  }
}
</script>
<template>
  <div class="heading" id="input-tools-title">
    {{ !kind ? "输入工具" : kind === "phrases" ? "快捷短语" : labels[kind] }}
    <button
      aria-label="关闭输入工具"
      :disabled="pending"
      @click="emit('close')"
    >
      <X />
    </button>
  </div>
  <template v-if="!kind">
    <button class="option" @click="kind = 'phrases'">快捷短语</button>
    <button v-if="skills" class="option" @click="emit('insert', '$')">
      $ · 选择技能
    </button>
    <button v-if="slash" class="option" @click="emit('insert', '/')">
      / · AGY 技能、工作流与自动化
    </button>
    <button v-for="t in available" :key="t" class="option" @click="choose(t)">
      {{ labels[t] }}
    </button>
  </template>
  <Phrases
    v-else-if="kind === 'phrases'"
    :profile="profile"
    :persistent="persistent"
    :memory="memory"
    @busy="lock"
    @save="emit('save', $event)"
    @insert="emit('insert', $event)"
  />
  <template v-else>
    <div class="identity">
      <strong>{{ host }}</strong
      >{{ literal(cwd) }}<br />会话 {{ thread }}
    </div>
    <p v-if="!allowed">此网关或会话不支持该操作，未发送。</p>
    <template v-else-if="!sent">
      <template v-if="kind === 'goal'">
        <p v-if="goal">
          当前目标 · {{ goal.status }} · {{ goal.tokensUsed }} Token<br />{{
            literal(goal.objective)
          }}
        </p>
        <label
          >目标内容<textarea
            v-model="text"
            maxlength="6000"
            :disabled="pending"
          />
        </label>
        <label
          ><input type="checkbox" v-model="active" :disabled="pending" />
          激活目标并允许 Codex 继续工作</label
        >
        <div class="choices">
          <button v-if="goal" :disabled="pending" @click="run(true)">
            清除目标
          </button>
          <button
            class="primary"
            :disabled="pending || goal === undefined || !text.trim()"
            @click="run()"
          >
            保存目标
          </button>
        </div>
      </template>
      <template v-if="kind === 'review'">
        <label
          >审查要求，留空审查未提交的变更<textarea
            :disabled="pending"
            v-model="text"
            maxlength="6000"
          />
        </label>
        <button class="primary" :disabled="pending" @click="run()">
          开始审查
        </button>
      </template>
      <template v-if="kind === 'compact'">
        <p>
          将压缩当前会话上下文，可能丢失细节。{{
            input ? "请先移除 /compact 后的参数。" : ""
          }}
        </p>
        <button class="primary" :disabled="pending || !!input" @click="run()">
          确认压缩
        </button>
      </template>
      <template v-if="kind === 'shell'">
        <p class="access-warning">
          将在这台 Mac
          上以网关运行账号的完整权限执行，绕过会话沙箱，可修改文件。仅执行你信任的命令。
        </p>
        <label
          >单行命令<textarea
            v-model="text"
            :disabled="pending"
            maxlength="6000"
            @input="confirmed = false"
          />
        </label>
        <pre dir="ltr">{{ literal(text.trim()) }}</pre>
        <label
          ><input type="checkbox" v-model="confirmed" :disabled="pending" />
          我已核对网关、目录和命令</label
        >
        <button
          class="primary"
          :disabled="
            pending || !confirmed || !text.trim() || /[\r\n]/.test(text)
          "
          @click="run()"
        >
          执行命令
        </button>
      </template>
    </template>
    <pre v-if="receipt" role="status">{{ receipt }}</pre>
    <p v-if="pending">处理中…</p>
    <p v-if="error" class="error">{{ error }}</p>
  </template>
</template>
<style scoped>
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  user-select: text;
}
input[type="checkbox"] {
  width: auto;
  margin: 0;
}
label {
  display: block;
  margin: 14px 0;
}
</style>
