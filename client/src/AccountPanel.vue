<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { X } from "lucide-vue-next";
import { accountName, type Account, type Usage, type Quota } from "./account";
import QuotaView from "./QuotaView.vue";
const props = defineProps<{
  profile: string;
  host: string;
  read: boolean;
  manage: boolean;
  credits: boolean;
  desktop: boolean;
  blocked: boolean;
}>();
const emit = defineEmits<{
  revoke: [msg?: string];
  close: [];
  lock: [value: boolean];
}>();
type Challenge = { id: string; url: string; code?: string };
const account = ref<Account | null>(),
  quota = ref<Quota>(),
  usage = ref<Usage>(),
  agy = ref<Quota>(),
  challenge = ref<Challenge>();
const busy = ref(false),
  warning = ref(""),
  key = ref(""),
  notice = ref(""),
  errors = ref<string[]>([]);
const labels = {
  chatgpt: "使用 ChatGPT 登录",
  chatgptDeviceCode: "使用设备码登录",
  apiKey: "使用 API Key 登录",
  logout: "退出登录",
  cancel: "取消登录",
  reset: "使用一次额度重置",
  credits: "发送点数申请邮件",
  usage_limit: "发送限额申请邮件",
};
type Action = keyof typeof labels;
const action = ref<Action>();
const outcomes: Record<string, string> = {
  accepted: "请求已受理，请核对当前账号。",
  canceled: "登录已取消",
  notFound: "登录请求已结束或已过期",
  reset: "额度已重置",
  nothingToReset: "没有需要重置的额度",
  noCredit: "没有可用的重置次数",
  alreadyRedeemed: "已使用过该重置权益",
  sent: "邮件已发送",
  cooldown_active: "申请过于频繁，请稍后再试",
};
let disposed = false;
function rpc<T>(request: object, engine = "codex") {
  return invoke<T>("account_action", {
    profile: props.profile,
    engine,
    request,
    previous: account.value ?? null,
  });
}
function failure(e: unknown, fallback: string) {
  if (disposed) return;
  const f = e as { kind?: string; message?: string };
  if (f?.kind === "revoked") emit("revoke", f.message);
  else errors.value.push(fallback);
}
async function refresh(force = false) {
  if (busy.value || disposed) return;
  busy.value = true;
  errors.value = [];
  action.value = undefined;
  key.value = "";
  account.value = undefined;
  quota.value = undefined;
  usage.value = undefined;
  agy.value = undefined;
  const jobs: Promise<void>[] = [];
  if (props.desktop)
    jobs.push(
      rpc<Quota>({ kind: "quota", force }, "agy")
        .then((v) => {
          agy.value = v;
        })
        .catch((e) => failure(e, "AGY 额度不可用，请在 Mac 核对 CLI")),
    );
  if (props.read)
    jobs.push(
      (async () => {
        try {
          const a = await rpc<Account | null>({ kind: "read" });
          if (disposed) return;
          account.value = a;
          if (a) challenge.value = undefined;
          if (a?.type === "chatgpt") {
            await Promise.all([
              rpc<Quota>({ kind: "quota", force })
                .then((v) => (quota.value = v))
                .catch((e) => failure(e, "Codex 额度不可用")),
              rpc<Usage>({ kind: "usage" })
                .then((v) => (usage.value = v))
                .catch((e) => failure(e, "账号每日用量不可用")),
            ]);
          }
        } catch (e) {
          failure(e, "Codex 账号状态不可用");
        }
      })(),
    );
  await Promise.all(jobs);
  busy.value = false;
}
function select(a?: Action) {
  key.value = "";
  action.value = a;
  notice.value = "";
  warning.value =
    a === "logout"
      ? "退出会影响连接到这台 Mac 的其他客户端和后续任务。"
      : a === "credits" || a === "usage_limit"
        ? "这将向工作区管理员发送一封申请邮件。"
        : a === "reset"
          ? "本操作会消耗一个重置权益。"
          : a === "cancel"
            ? "终止当前登录请求。"
            : "这将更改这台 Mac 上 Codex 使用的账号。";
}
async function submit() {
  const a = action.value;
  if (!a || busy.value || props.blocked || account.value === undefined) return;
  const request =
    a === "logout" || a === "reset"
      ? { kind: a }
      : a === "cancel"
        ? { kind: a, id: challenge.value?.id }
        : a === "credits" || a === "usage_limit"
          ? { kind: "notify", category: a }
          : {
              kind: "login",
              method: a,
              key: a === "apiKey" ? key.value.trim() : undefined,
            };
  busy.value = true;
  emit("lock", true);
  action.value = undefined;
  key.value = "";
  errors.value = [];
  let reload = false;
  try {
    const result = await rpc<Challenge & { status?: string }>(request);
    if (disposed) return;
    if (result.id) {
      challenge.value = result;
      notice.value = "请完成登录，然后刷新账号。";
    } else {
      challenge.value = undefined;
      notice.value = outcomes[result.status ?? ""] ?? "请刷新核对结果";
      reload = true;
    }
  } catch (e) {
    const msg = (e as { message?: string })?.message;
    failure(e, msg || "操作未确认，请在 Mac 核对。不会自动重试。");
    account.value = undefined;
    quota.value = undefined;
    usage.value = undefined;
  } finally {
    busy.value = false;
    emit("lock", false);
  }
  if (reload) await refresh();
}
async function open() {
  if (!challenge.value) return;
  try {
    await invoke("open_web", { href: challenge.value.url });
  } catch {
    notice.value = "无法打开系统浏览器，请在 Mac 完成登录。";
  }
}
onMounted(() => void refresh());
onBeforeUnmount(() => {
  disposed = true;
  key.value = "";
  challenge.value = undefined;
});
</script>
<template>
  <div class="heading" id="accountTitle">
    账号与额度<button aria-label="关闭账号" @click="emit('close')">
      <X />
    </button>
  </div>
  <div class="identity">当前 Mac · {{ host }}</div>
  <button :disabled="busy" @click="refresh(true)">刷新账号与额度</button>
  <p v-if="busy" role="status">正在核对…</p>
  <p v-if="notice" role="status">{{ notice }}</p>
  <p class="error" v-for="e in errors" :key="e">{{ e }}</p>
  <template v-if="read && account !== undefined">
    <strong>Codex · {{ accountName(account) }}</strong>
    <p v-if="!manage">此网关只支持查看账号</p>
    <p v-else-if="blocked">请先暂停跟踪并处理待核对消息。</p>
    <template v-if="challenge">
      <p v-if="challenge.code">
        设备码 <code>{{ challenge.code }}</code>，仅在自己的登录页面使用。
      </p>
      <p v-else>
        若登录页面回调到 localhost，请在运行 Codex 的 Mac
        上完成登录。手机可改用设备码。
      </p>
      <button @click="open()">打开登录页面</button>
      <p>关闭面板会清除本机页面中的登录信息。需要终止登录时请先取消。</p>
    </template>
    <template v-if="!blocked && !busy">
      <template v-if="action">
        <p class="access-warning">
          {{ warning }}<br />{{ host }} · {{ accountName(account) }}
        </p>
        <label v-if="action === 'apiKey'"
          >API Key<input
            type="password"
            maxlength="4096"
            autocomplete="off"
            autocapitalize="none"
            :spellcheck="false"
            v-model="key"
        /></label>
        <div class="choices">
          <button @click="select()">返回</button>
          <button
            class="primary"
            :disabled="action === 'apiKey' && !key.trim()"
            @click="submit()"
          >
            确认{{ labels[action] }}
          </button>
        </div>
      </template>
      <template v-else>
        <template v-if="manage">
          <button v-if="account" class="option" @click="select('logout')">
            退出登录
          </button>
          <button
            v-else-if="challenge"
            class="option"
            @click="select('cancel')"
          >
            取消登录
          </button>
          <template v-else>
            <button
              v-for="method in [
                'chatgpt',
                'chatgptDeviceCode',
                'apiKey',
              ] as const"
              :key="method"
              class="option"
              @click="select(method)"
            >
              {{ labels[method] }}
            </button>
          </template>
        </template>
        <template v-if="credits && account?.type === 'chatgpt' && quota">
          <button class="option" v-if="quota.resets" @click="select('reset')">
            {{ labels.reset }}
          </button>
          <template v-if="account.workspace">
            <button class="option" @click="select('credits')">
              {{ labels.credits }}
            </button>
            <button class="option" @click="select('usage_limit')">
              {{ labels.usage_limit }}
            </button>
          </template>
        </template>
      </template>
    </template>
    <QuotaView :quota="quota" :usage="usage" />
  </template>
  <QuotaView v-if="agy" :quota="agy" :usage="agy.history" desktop />
</template>
