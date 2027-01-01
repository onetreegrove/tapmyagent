<script setup lang="ts">
import { ref, onMounted, computed, onBeforeUnmount } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { X } from "lucide-vue-next";
import {
  type Route,
  type Report,
  type Routes,
  methods,
  authLabels,
  editor,
  payload,
  guidance,
  uptime,
} from "./proxy";
const props = defineProps<{
  profile: string;
  address: string;
  pem: string;
  pairing: boolean;
  selected?: string;
  blocked: boolean;
  viewer: boolean;
}>();
const emit = defineEmits<{
  close: [];
  lock: [v: boolean];
  choose: [route?: Route];
  changed: [];
  revoke: [message: string];
}>();
const routes = ref<Routes>({ current: null, rows: [] }),
  busy = ref(false),
  problem = ref(""),
  note = ref(""),
  reason = ref(""),
  report = ref<Report>();
const editing = ref(false),
  original = ref<Route>(),
  draft = ref(editor()),
  removing = ref<Route>(),
  ready = ref(false);
const currentId = computed(() =>
  props.pairing ? props.selected : routes.value.current,
);
const current = computed(() =>
  routes.value.rows.find((r) => r.id === currentId.value),
);
const http = computed(() => ["http", "https"].includes(draft.value.protocol));
const state: Record<string, string> = {
  online: "在线",
  history: "仅历史记录",
  offline: "离线",
  unknown: "状态未知",
};
let disposed = false;
function reset() {
  problem.value = note.value = reason.value = "";
  report.value = undefined;
  removing.value = undefined;
}
function edit(row?: Route) {
  reset();
  original.value = row;
  draft.value = editor(row);
  editing.value = true;
}
function cancel() {
  editing.value = false;
  draft.value = editor();
  original.value = undefined;
  reset();
}
function clearCredentials() {
  Object.assign(draft.value, {
    secret: "",
    privateKey: "",
    clearSecret: false,
    headers: "",
    replaceHeaders: false,
  });
}
function changeProtocol() {
  draft.value.auth = methods[draft.value.protocol][0];
  draft.value.username = "";
  draft.value.fingerprint = "";
  draft.value.localDns = false;
  clearCredentials();
}
async function keyFile(event: Event) {
  const input = event.target as HTMLInputElement,
    file = input.files?.[0],
    d = draft.value;
  input.value = "";
  d.privateKey = "";
  problem.value = "";
  if (!file) return;
  if (file.size > 1024 * 1024) {
    problem.value = "私钥不能超过 1 MiB";
    return;
  }
  busy.value = true;
  try {
    const key = await file.text();
    if (!/^-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----/.test(key)) throw Error();
    d.privateKey = key;
  } catch {
    problem.value = "请选择 OpenSSH 或 PEM 格式私钥";
  } finally {
    busy.value = false;
  }
}
async function settings(action: {
  kind: string;
  id?: string;
  draft?: ReturnType<typeof payload>;
}) {
  if (busy.value || (action.kind !== "list" && props.blocked)) return;
  reset();
  busy.value = true;
  emit("lock", true);
  try {
    const before = routes.value.current;
    const data = await invoke<Routes>("proxy_settings", {
      profile: props.profile || null,
      action,
    });
    if (disposed) return;
    routes.value = data;
    ready.value = true;
    if (action.kind === "list") return;
    cancel();
    if (action.kind === "save")
      note.value = action.id
        ? "代理已更新"
        : "代理已创建，请选择使用的连接方式。";
    if (props.pairing && current.value) emit("choose", current.value);
    if (
      before !== data.current ||
      (action.kind === "save" && action.id && before === action.id)
    )
      emit("changed");
  } catch (e) {
    problem.value = typeof e === "string" ? e : "设置失败，请核对代理内容";
  } finally {
    busy.value = false;
    emit("lock", false);
  }
}
function save() {
  try {
    void settings({
      kind: "save",
      id: original.value?.id,
      draft: payload(draft.value),
    });
  } catch (e) {
    problem.value = (e as Error).message;
  }
}
function choose(row?: Route) {
  reset();
  if (props.pairing) {
    emit("choose", row);
    note.value = "已选择" + (row?.name ?? "直连");
  } else void settings(row ? { kind: "bind", id: row.id } : { kind: "direct" });
}
async function diagnose() {
  if (busy.value) return;
  reset();
  busy.value = true;
  try {
    const request = props.pairing
      ? {
          kind: "preflight",
          address: props.address.trim(),
          pem: props.pem.trim(),
          proxy: currentId.value ?? null,
        }
      : { kind: "current" };
    const result = await invoke<Report>("diagnose_gateway", {
      profile: props.profile || null,
      request,
    });
    if (!disposed) report.value = result;
  } catch (e) {
    if (disposed) return;
    const f = e as { kind?: string; message?: string };
    problem.value = f.message ?? "连接检测失败";
    reason.value = guidance[f.kind ?? "configuration"];
    if (f.kind === "revoked")
      emit("revoke", problem.value + " " + reason.value);
  } finally {
    busy.value = false;
  }
}
onMounted(() => void settings({ kind: "list" }));
onBeforeUnmount(() => {
  disposed = true;
  draft.value = editor();
});
</script>
<template>
  <div class="heading" id="proxyTitle">
    {{ editing ? (original ? "编辑代理" : "新增代理") : "连接与诊断" }}
    <button aria-label="关闭连接与诊断" @click="emit('close')"><X /></button>
  </div>
  <form v-if="editing" @submit.prevent="save" autocomplete="off">
    <fieldset :disabled="busy || blocked">
      <label
        >代理名称<input v-model="draft.name" maxlength="80" required
      /></label>
      <label
        >代理协议<select v-model="draft.protocol" @change="changeProtocol">
          <option value="https">HTTPS CONNECT</option>
          <option value="http">HTTP CONNECT</option>
          <option value="socks5">SOCKS5</option>
          <option value="ssh">SSH</option>
        </select></label
      >
      <label
        >主机和端口<input
          v-model="draft.host"
          @input="clearCredentials"
          placeholder="proxy.example.com:8080"
          required
          autocapitalize="none"
          :spellcheck="false"
      /></label>
      <label
        >认证方式<select v-model="draft.auth" @change="clearCredentials">
          <option v-for="a in methods[draft.protocol]" :key="a" :value="a">
            {{ authLabels[a] }}
          </option>
        </select></label
      >
      <p
        class="access-warning"
        v-if="draft.protocol === 'http' || draft.protocol === 'socks5'"
      >
        此代理连接未加密，认证信息可能被网络中的其他人读取。仅在可信网络使用。
      </p>
      <label v-if="['password', 'key', 'basic'].includes(draft.auth)"
        >用户名<input
          required
          v-model="draft.username"
          @input="clearCredentials"
          autocapitalize="none"
          :spellcheck="false"
      /></label>
      <label v-if="draft.protocol === 'ssh'"
        >SSH 主机指纹<input
          required
          v-model="draft.fingerprint"
          @input="clearCredentials"
          placeholder="SHA256:…"
          autocapitalize="none"
          :spellcheck="false"
        />请使用从可信渠道获取的主机指纹。</label
      >
      <label v-if="draft.auth === 'key'"
        >私钥文件<input type="file" @change="keyFile" />{{
          draft.privateKey
            ? "已选择新私钥"
            : original?.hasKey
              ? "原私钥已保存"
              : ""
        }}</label
      >
      <label v-if="draft.auth !== 'none'"
        >{{
          draft.auth === "bearer"
            ? "代理令牌"
            : draft.auth === "key"
              ? "私钥口令（可选）"
              : "代理密码"
        }}
        <input
          type="password"
          v-model="draft.secret"
          autocomplete="new-password"
          :placeholder="original?.hasSecret ? '认证目标不变时留空沿用' : ''"
      /></label>
      <label v-if="draft.auth === 'key' && original?.hasSecret && !draft.secret"
        ><input type="checkbox" v-model="draft.clearSecret" />清除原口令</label
      >
      <label v-if="draft.protocol === 'socks5'"
        ><input
          type="checkbox"
          v-model="draft.localDns"
        />在手机解析网关域名，默认由代理解析</label
      >
      <template v-if="http">
        <label v-if="original?.hasHeaders"
          ><input
            type="checkbox"
            v-model="draft.replaceHeaders"
            @change="draft.headers = ''"
          />替换已保存的请求头，留空将清除</label
        >
        <label v-if="!original?.hasHeaders || draft.replaceHeaders"
          >自定义 CONNECT 请求头<textarea
            :spellcheck="false"
            autocapitalize="none"
            placeholder="每行一个，例如 X-Region: office"
            v-model="draft.headers"
          />
        </label>
      </template>
      <p v-if="original?.bound.length" class="access-warning">
        修改会影响已绑定的网关 {{ original.bound.join("、") }}
      </p>
      <p>
        绑定到已保存的网关后，代理配置和凭据会一起加密保存。其他代理只保留到应用进程退出。
      </p>
      <div class="choices">
        <button type="button" @click="cancel">取消</button
        ><button class="primary">保存代理</button>
      </div>
    </fieldset>
  </form>
  <template v-else-if="ready">
    <div class="identity">
      <strong>{{ address || "请先填写网关地址" }}</strong>当前连接 ·
      {{ current?.name ?? (currentId ? "代理不可用" : "直连") }}
    </div>
    <button
      class="primary"
      :disabled="busy || !address.trim() || address === 'wss://'"
      @click="diagnose"
    >
      {{ pairing ? "检测网关证书" : "检测连接" }}
    </button>
    <p v-if="pairing">仅检测到网关的 TLS 连接，不使用配对码。</p>
    <div v-if="report" class="report" role="status">
      <strong
        >{{ pairing ? "网关证书验证通过" : "网关在线" }} ·
        {{ report.ms }} ms</strong
      >
      <p v-if="report.version">
        版本 {{ report.version
        }}<span v-if="report.uptime != null">
          · 已运行 {{ uptime(report.uptime) }}</span
        >
      </p>
      <p v-if="!pairing && viewer">只读设备仅能查看已获授权的引擎。</p>
      <p v-if="report.engines && !report.engines.length">
        没有可见引擎，请检查授权与 Mac 设置。
      </p>
      <div v-for="e in report.engines" :key="e.id">
        <b>{{ e.name }} · {{ state[e.status] }}</b>
        <small v-if="!e.supported">协议不兼容，请核对网关与客户端版本。</small>
        <small v-else-if="e.status !== 'online'">{{
          e.id === "agy"
            ? "请启动 AGY 并检查桌面扩展。"
            : "请在 Mac 启动引擎并检查网关配置。"
        }}</small>
      </div>
    </div>
    <p v-if="blocked">请先暂停任务跟踪或等待当前操作结束，再更改代理。</p>
    <div class="choices">
      <button v-if="current" :disabled="busy || blocked" @click="choose()">
        切换直连</button
      ><button :disabled="busy || blocked" @click="edit()">新增代理</button>
    </div>
    <section v-for="r in routes.rows" :key="r.id">
      <strong>{{ r.name }}{{ current?.id === r.id ? " · 使用中" : "" }}</strong>
      <div>{{ r.address }}</div>
      <small
        >{{ authLabels[r.auth] }} · {{ r.saved ? "已加密保存" : "仅内存" }} ·
        {{ r.bound.length }} 台网关</small
      >
      <template v-if="removing === r">
        <p>删除此代理并清除凭据？</p>
        <div class="choices">
          <button @click="removing = undefined">取消</button
          ><button
            :disabled="busy || blocked"
            @click="settings({ kind: 'delete', id: r.id })"
          >
            确认删除
          </button>
        </div>
      </template>
      <div v-else class="choices">
        <button
          v-if="current?.id !== r.id"
          :disabled="busy || blocked"
          @click="choose(r)"
        >
          {{ pairing ? "选择代理" : "绑定此网关" }}
        </button>
        <button :disabled="busy || blocked" @click="edit(r)">编辑</button>
        <button
          :disabled="busy || blocked || !!r.bound.length || currentId === r.id"
          @click="removing = r"
        >
          删除
        </button>
      </div>
      <small v-if="r.bound.length"
        >删除前请先解除绑定 · {{ r.bound.join("、") }}</small
      >
    </section>
  </template>
  <p v-if="busy" role="status">处理中…</p>
  <p v-if="problem" class="error" role="alert">{{ problem }} {{ reason }}</p>
  <p v-if="note" role="status">{{ note }}</p>
</template>
<style scoped>
.identity,
.report {
  overflow-wrap: anywhere;
}
.report small {
  display: block;
}
fieldset {
  padding: 0;
  margin: 0;
  min-width: 0;
  border: 0;
}
label {
  display: block;
  margin: 12px 0;
}
label input[type="checkbox"] {
  display: inline-block;
  width: auto;
  margin-right: 8px;
}
section {
  display: block;
  padding: 12px 0;
  border-top: 1px solid #dbe6e1;
  overflow-wrap: anywhere;
}
small {
  color: #506b63;
}
.report {
  margin: 12px 0;
  padding: 12px;
  background: #eef7f3;
  border-radius: 12px;
}
.choices {
  margin: 8px 0;
  flex-wrap: wrap;
}
</style>
