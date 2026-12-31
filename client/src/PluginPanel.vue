<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, computed } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { X } from "lucide-vue-next";
import { accountName, type Account } from "./account";
import { literal } from "./project";
const props = defineProps<{
  profile: string;
  host: string;
  manage: boolean;
  blocked: boolean;
}>();
const emit = defineEmits<{
  close: [];
  lock: [value: boolean];
  revoke: [msg?: string];
}>();
type Plugin = {
  id: string;
  name: string;
  market?: string;
  path?: string;
  version?: string;
  installed?: boolean;
  enabled?: boolean;
  available?: boolean;
  remote?: string;
  description?: string;
  targets?: object[];
  url?: string;
  visibility?: string;
};
type Catalog = { owner: Account | null; rows: Plugin[]; partial: boolean };
type Detail = {
  description?: string;
  skills: string[];
  apps?: number;
  hooks?: number;
};
const labels = {
  install: "安装插件",
  uninstall: "卸载插件",
  checkout: "检出到 Mac",
  delete: "删除共享插件",
  update: "更新共享设置",
  save: "发布本地插件",
};
type Mutation = keyof typeof labels;
const shared = ref(false),
  busy = ref(false),
  error = ref(""),
  notice = ref(""),
  query = ref(""),
  catalog = ref<Catalog>(),
  selected = ref<Plugin>(),
  action = ref<Mutation>(),
  detail = ref<Detail>(),
  contents = ref(""),
  path = ref(""),
  visibility = ref("PRIVATE"),
  targets = ref("[]"),
  confirm = ref(false);
const rows = computed(
  () =>
    catalog.value?.rows.filter((r) =>
      [r.name, r.market, r.id]
        .join(" ")
        .toLowerCase()
        .includes(query.value.trim().toLowerCase()),
    ) ?? [],
);
let disposed = false;
function rpc<T>(request: object) {
  return invoke<T>("plugin_action", {
    profile: props.profile,
    shared: shared.value,
    action: request,
    row: selected.value ?? null,
    previous: catalog.value?.owner ?? null,
  });
}
async function run(fn: () => Promise<void>, write = false) {
  if (busy.value || disposed) return;
  busy.value = true;
  error.value = "";
  notice.value = "";
  if (write) emit("lock", true);
  try {
    await fn();
  } catch (e) {
    if (disposed) return;
    const f = e as { kind?: string; message?: string };
    if (f?.kind === "revoked") emit("revoke", f.message);
    else error.value = f?.message || "读取失败，请刷新后重试";
    if (write) {
      reset();
      catalog.value = undefined;
    }
  } finally {
    busy.value = false;
    if (write) emit("lock", false);
  }
}
function reset() {
  selected.value = undefined;
  action.value = undefined;
  detail.value = undefined;
  contents.value = "";
  confirm.value = false;
  path.value = "";
  targets.value = "[]";
  visibility.value = "PRIVATE";
}
function load(tab = shared.value) {
  void run(async () => {
    reset();
    catalog.value = undefined;
    query.value = "";
    shared.value = tab;
    catalog.value = await rpc<Catalog>({ kind: "list" });
  });
}
function open(row: Plugin) {
  reset();
  selected.value = row;
  notice.value = "";
  error.value = "";
  if (!shared.value)
    void run(async () => {
      detail.value = await rpc<Detail>({ kind: "detail" });
    });
}
function showSkill(name: string) {
  void run(async () => {
    contents.value =
      (await rpc<{ contents?: string }>({ kind: "skill", name })).contents ||
      "暂无技能正文";
  });
}
function choose(kind: Mutation) {
  action.value = kind;
  confirm.value = false;
  notice.value = "";
  error.value = "";
  const row = selected.value;
  path.value = row?.path ?? "";
  visibility.value = row?.visibility === "UNLISTED" ? "UNLISTED" : "PRIVATE";
  targets.value = JSON.stringify(row?.targets ?? [], null, 2);
}
function apply() {
  const kind = action.value;
  if (!kind || busy.value || props.blocked || !props.manage || !confirm.value)
    return;
  let request: object = { kind };
  if (kind === "save" || kind === "update") {
    try {
      const data = JSON.parse(targets.value);
      if (!Array.isArray(data)) throw Error();
      request = {
        kind,
        visibility: visibility.value,
        targets: data,
        ...(kind === "save" ? { path: path.value.trim() } : {}),
      };
    } catch {
      error.value = "共享目标必须是 JSON 数组";
      return;
    }
  }
  void run(async () => {
    const result = await rpc<{ authRequired: boolean }>(request);
    if (disposed) return;
    reset();
    catalog.value = undefined;
    notice.value =
      labels[kind] +
      "已受理。" +
      (result.authRequired ? "请在 Mac 上完成应用授权。" : "");
    catalog.value = await rpc<Catalog>({ kind: "list" });
  }, true);
}
onMounted(() => load());
onBeforeUnmount(() => (disposed = true));
</script>
<template>
  <div class="heading" id="plugins-title">
    插件与共享扩展<button aria-label="关闭扩展" @click="emit('close')">
      <X />
    </button>
  </div>
  <div class="identity">
    {{ host }} · {{ catalog ? accountName(catalog.owner) : "Codex" }}
  </div>
  <div class="choices">
    <button :disabled="busy" :class="{ primary: !shared }" @click="load(false)">
      插件目录
    </button>
    <button :disabled="busy" :class="{ primary: shared }" @click="load(true)">
      共享扩展
    </button>
    <button :disabled="busy" @click="load()">刷新</button>
  </div>
  <p v-if="notice" role="status">{{ notice }}</p>
  <p v-if="error" class="error">{{ error }}</p>
  <p v-if="busy">处理中…</p>
  <p v-if="catalog?.partial">部分市场不可用或目录超出上限</p>
  <template v-if="catalog">
    <p v-if="!manage || blocked">
      仅查看。管理需要网关支持并暂停跟踪、核对未决消息。
    </p>
    <template v-if="!selected && !action">
      <button
        v-if="shared && manage && !blocked"
        class="option"
        @click="choose('save')"
      >
        发布本地插件
      </button>
      <input
        v-model="query"
        aria-label="查找扩展"
        placeholder="按名称或市场筛选"
        type="search"
      />
      <p v-if="!rows.length">没有匹配的扩展</p>
      <button
        v-for="row in rows"
        :key="row.id"
        class="option"
        @click="open(row)"
      >
        {{ row.name }} · {{ shared ? row.visibility || "共享" : row.market }}
        {{ row.installed ? (row.enabled ? "已启用" : "已安装") : "" }}
      </button>
    </template>
    <template v-else>
      <button :disabled="busy" @click="reset()">返回目录</button>
      <template v-if="selected">
        <h3>{{ selected.name }} {{ selected.version }}</h3>
        <p>{{ selected.market }} · {{ selected.id }}</p>
        <p v-if="selected.path">{{ literal(selected.path) }}</p>
        <p>{{ detail?.description || selected.description }}</p>
        <template v-if="!action">
          <p v-if="detail">
            应用 {{ detail.apps ?? 0 }} · 钩子 {{ detail.hooks ?? 0 }}
          </p>
          <button
            v-for="skill in detail?.skills"
            :key="skill"
            :disabled="busy || !selected.remote"
            @click="showSkill(skill)"
          >
            {{ skill }}
          </button>
          <pre v-if="contents">{{ literal(contents) }}</pre>
          <button
            v-if="selected.url"
            @click="run(() => invoke('open_web', { href: selected?.url }))"
          >
            打开分享链接
          </button>
          <template v-if="manage && !blocked && !busy">
            <template v-if="shared">
              <button class="option" @click="choose('checkout')">
                检出到 Mac
              </button>
              <button class="option" @click="choose('update')">
                更新共享设置
              </button>
              <button class="option" @click="choose('save')">
                更新本地插件发布
              </button>
              <button class="option" @click="choose('delete')">
                删除共享插件
              </button>
            </template>
            <button
              class="option"
              v-else-if="selected.installed"
              @click="choose('uninstall')"
            >
              卸载插件
            </button>
            <button
              class="option"
              v-else-if="selected.available"
              @click="choose('install')"
            >
              安装插件
            </button>
            <p v-else>当前不可安装，请在 Mac 核对策略和授权要求。</p>
          </template>
        </template>
      </template>
      <template v-if="action">
        <h3>{{ labels[action] }}</h3>
        <template v-if="action === 'save' || action === 'update'">
          <label v-if="action === 'save'"
            >Mac 上的插件目录<input
              v-model="path"
              placeholder="绝对路径"
              @input="confirm = false"
          /></label>
          <label
            >可见范围<select v-model="visibility" @change="confirm = false">
              <option value="PRIVATE">私有</option>
              <option value="UNLISTED">不公开列出</option>
            </select></label
          >
          <label
            >共享目标 JSON 数组<textarea
              v-model="targets"
              rows="5"
              @input="confirm = false"
            />
          </label>
          <p>
            每项填写 principalType（user、group 或
            workspace）、principalId、role（reader 或
            editor）。空数组将清除共享目标。
          </p>
        </template>
        <p class="access-warning">
          {{
            action === "save"
              ? "将把所选 Mac 目录中的插件内容上传到共享服务。"
              : action === "delete"
                ? "删除后其他人将无法继续使用此共享插件。"
                : action === "update"
                  ? "将替换原有共享范围与目标。"
                  : "将修改当前网关所在 Mac 上的插件文件或配置。"
          }}
        </p>
        <label
          ><input type="checkbox" v-model="confirm" />
          已核对网关、账号和操作范围</label
        >
        <div class="choices">
          <button :disabled="busy" @click="action = undefined">取消</button>
          <button
            class="primary"
            :disabled="
              busy || !confirm || blocked || (action === 'save' && !path.trim())
            "
            @click="apply()"
          >
            确认{{ labels[action] }}
          </button>
        </div>
      </template>
    </template>
  </template>
</template>
<style scoped>
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  user-select: text;
}
label {
  display: block;
  margin: 12px 0;
}
input[type="checkbox"] {
  width: auto;
}
</style>
