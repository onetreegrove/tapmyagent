<script setup lang="ts">
import { computed, ref } from "vue";
import { X } from "lucide-vue-next";
import type { Prompt } from "./useTurn";

const props = defineProps<{
  prompt: Prompt;
  title: string;
  sending: boolean;
  answer: (
    prompt: Prompt,
    decision: string,
    answers: string[],
  ) => Promise<void>;
}>();
defineEmits<{ close: [] }>();
// The parent keys the component by a single-use request id.
const card = props.prompt.card;
const questions = card.questions ?? [];
const selected = ref(questions.map(() => -1));
const custom = ref(questions.map(() => ""));
const answers = computed(() =>
  questions.map(
    (q, i) => q.options?.[selected.value[i]]?.label ?? custom.value[i],
  ),
);
const invalid = computed(() =>
  answers.value.some(
    (a) => !a.trim() || new TextEncoder().encode(a).length > 8192,
  ),
);
const error = ref("");
const heading =
  card.kind === "input" || card.kind === "steer"
    ? "补充输入"
    : card.kind === "permissions"
      ? "本轮权限"
      : card.kind === "file"
        ? "文件变更"
        : card.action === "writeStdin"
          ? "终端输入"
          : "命令审批";
function label(decision: string) {
  if (decision === "steer") return "发送补充";
  if (decision === "answer") return "提交答案";
  if (decision === "decline") return "拒绝";
  if (decision === "cancel") return "取消本轮";
  return card.kind === "permissions" ? "允许本轮" : "仅允许一次";
}
function literal(text: string) {
  return text.replace(
    /[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g,
    (c) =>
      JSON.stringify(c)
        .slice(1, -1)
        .replace(c, "\\u" + c.charCodeAt(0).toString(16).padStart(4, "0")),
  );
}
async function respond(choice: string) {
  if (props.sending || invalid.value) return;
  error.value = "";
  try {
    await props.answer(props.prompt, choice, answers.value);
  } catch (e) {
    error.value = String(e);
  }
}
</script>
<template>
  <div class="heading">
    <span id="promptTitle">{{ heading }}</span>
    <button aria-label="稍后处理" @click="$emit('close')"><X /></button>
  </div>
  <p class="context">Codex · {{ title }}</p>
  <p v-if="card.reason" class="reason">{{ card.reason }}</p>
  <p v-if="card.environment">环境 {{ literal(card.environment) }}</p>
  <p v-if="card.cwd">目录 {{ literal(card.cwd) }}</p>
  <pre v-if="card.command">{{ literal(card.command) }}</pre>
  <template v-if="card.network"
    ><b>网络访问</b>
    <pre>{{ JSON.stringify(card.network, null, 2) }}</pre>
  </template>
  <template v-if="card.permissions"
    ><b>请求的权限</b>
    <pre>{{ JSON.stringify(card.permissions, null, 2) }}</pre>
  </template>
  <p v-if="card.root">请求持续写入 {{ card.root }}，请在 Mac 审核。</p>
  <div v-for="(change, i) in card.changes" :key="i">
    <b>{{ change.kind.type }} · {{ literal(change.path) }}</b>
    <p v-if="change.kind.move_path">
      移至 {{ literal(change.kind.move_path) }}
    </p>
    <pre>{{ literal(change.diff) }}</pre>
  </div>
  <p
    v-if="
      card.kind !== 'steer' &&
      card.kind !== 'input' &&
      !card.choices.includes('accept')
    "
  >
    本机无法批准此请求。需要允许时请在 Mac 核对。
  </p>
  <fieldset v-for="(q, i) in questions" :key="q.id" :disabled="sending">
    <legend>{{ q.header }}</legend>
    <div class="question">{{ q.question }}</div>
    <button
      v-for="(o, j) in q.options"
      :key="j"
      class="option"
      :aria-pressed="selected[i] === j"
      @click="selected[i] = j"
    >
      <strong>{{ o.label }}</strong><span>{{ o.description }}</span>
    </button>
    <template v-if="!q.options?.length || q.isOther">
      <input
        v-if="q.isSecret"
        type="password"
        autocomplete="off"
        :aria-label="q.question"
        placeholder="填写答案"
        v-model="custom[i]"
        @focus="selected[i] = -1"
      />
      <textarea
        v-else
        rows="2"
        :aria-label="q.question"
        v-model="custom[i]"
        @focus="selected[i] = -1"
        @input="selected[i] = -1"
        :placeholder="q.options?.length ? '其他答案' : '填写答案'"
      />
    </template>
  </fieldset>
  <div class="error" v-if="error" role="alert">{{ error }}</div>
  <div class="actions">
    <button
      v-for="choice in card.choices"
      :key="choice"
      :data-choice="choice"
      :class="{
        primary:
          choice === 'accept' || choice === 'answer' || choice === 'steer',
      }"
      :disabled="sending || invalid"
      @click="respond(choice)"
    >
      {{ label(choice) }}
    </button>
  </div>
</template>
<style scoped>
.heading {
  justify-content: space-between;
}
.context {
  margin-top: 2px;
}
.reason,
.question {
  font-size: 15px;
  color: #192f2b;
  white-space: pre-wrap;
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  border-radius: 10px;
  margin: 8px 0;
  direction: ltr;
  unicode-bidi: isolate;
}
fieldset {
  padding: 0;
  border: 0;
  min-width: 0;
  margin: 14px 0;
}
legend {
  font-weight: 600;
  color: #155c51;
}
.option {
  display: block;
  border: 1px solid #d8e5df;
  width: 100%;
  margin-top: 8px;
  padding: 10px 12px;
}
.option span {
  display: block;
  color: #536d65;
  font-size: 13px;
}
.option[aria-pressed="true"] {
  background: #e7f4ee;
  border-color: #155c51;
}
input,
textarea {
  border: 1px solid #c2d6cf;
  border-radius: 9px;
  padding: 10px;
  margin: 10px 0 0;
  width: 100%;
  font-size: 16px;
  height: auto;
}
.actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 6px;
  margin-top: 16px;
}
.actions button {
  min-height: 44px;
  font-weight: 600;
}
</style>
