<script setup lang="ts">
import { ref, computed, onMounted, nextTick } from "vue";
import { invoke, isTauri } from "@tauri-apps/api/core";
import {
  Search,
  Menu,
  RefreshCw,
  Monitor,
  ChevronRight,
  BookOpen,
  Plug,
  X,
  Folder,
  Terminal,
  LockKeyhole,
  ArrowDown,
  TriangleAlert,
} from "lucide-vue-next";
import {
  engines,
  examples,
  messages,
  type Msg,
  type Thread,
  type Engine,
} from "./demo";
type Page<T> = { data: T[]; nextCursor?: string | null };
type SessionInfo = {
  address: string;
  id: string;
  role: string;
  saved: boolean;
};
const android = isTauri() && /Android/i.test(navigator.userAgent);
const remember = ref(false),
  saved = ref(false),
  damaged = ref(false);
const more = ref<string>(),
  older = ref<string>();
const seen = new Set<string>();
const live = ref(""),
  busy = ref(false),
  error = ref(""),
  query = ref(""),
  drawer = ref(false);
const modal = ref<HTMLDialogElement>(),
  address = ref("wss://"),
  code = ref(""),
  pem = ref(""),
  device = ref("");
const list = ref<Engine[]>(engines),
  engine = ref("codex"),
  rows = ref<Thread[]>([]),
  selected = ref<Thread>(),
  chat = ref<Msg[]>([]);
const current = computed(() => list.value.find((e) => e.id === engine.value));
const title = (t: Thread) => t.name || t.preview || t.id;
const project = (t: Thread) =>
  t.cwd?.split(/[\\/]/).filter(Boolean).pop() || "未分组";
const filtered = computed(() =>
  rows.value.filter((t) =>
    (title(t) + " " + project(t))
      .toLowerCase()
      .includes(query.value.trim().toLowerCase()),
  ),
);
const available = (e: Engine) =>
  e.protocol === "agent-v1" &&
  ["online", "history"].includes(e.status) &&
  ["thread.list", "activity.groups", "activity.snapshots"].every((c) =>
    e.capabilities?.includes(c),
  );
async function run(fn: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    await fn();
  } catch (e) {
    error.value = String(e);
    if (live.value && error.value.includes("设备授权已失效")) {
      clear();
      list.value = [];
      drawer.value = false;
    }
  } finally {
    busy.value = false;
  }
}
function clear() {
  more.value = older.value = undefined;
  seen.clear();
  rows.value = [];
  chat.value = [];
  selected.value = undefined;
}
async function threads() {
  const page = await invoke<Page<Thread>>("browse", {
    engine: engine.value,
    cursor: more.value,
  });
  const known = new Map(rows.value.map((row) => [row.id, row]));
  for (const row of page.data) known.set(row.id, row);
  rows.value = Array.from(known.values());
  more.value = page.nextCursor || undefined;
}
async function historyPage() {
  const result = await invoke<Page<{ id: string; items: unknown[] }>>(
    "browse",
    {
      engine: engine.value,
      thread: selected.value?.id,
      cursor: older.value,
    },
  );
  const main = document.querySelector("main");
  const position = main && older.value ? main.scrollHeight - main.scrollTop : 0;
  const page = result.data.filter((t) => !t.id || !seen.has(t.id));
  const batch = messages(page);
  for (const turn of page) if (turn.id) seen.add(turn.id);
  chat.value = [...batch, ...chat.value];
  older.value = result.nextCursor || undefined;
  await nextTick();
  if (main && position) main.scrollTop = main.scrollHeight - position;
}
async function read(t: Thread) {
  seen.clear();
  older.value = undefined;
  selected.value = t;
  drawer.value = false;
  chat.value = [];
  document.querySelector("main")?.scrollTo(0, 0);
  if (!live.value) {
    chat.value = examples[+t.id]
      .slice(3)
      .map((text, i) => ({ user: i % 2 === 0, text }));
    return;
  }
  await historyPage();
}
async function load(id: string, keep?: Thread) {
  engine.value = id;
  query.value = "";
  clear();
  if (!id) return;
  if (live.value) await threads();
  else
    rows.value = examples
      .map(([type, name, cwd], i) => ({ type, name, cwd, id: String(i) }))
      .filter((t) => t.type === id);
  const first =
    rows.value.find((t) => t.id === keep?.id) ||
    (more.value && keep) ||
    rows.value[0];
  if (first) await read(first);
}
async function refresh() {
  const keep = selected.value;
  if (live.value) {
    clear();
    list.value = [];
    list.value = (await invoke<{ engines: Engine[] }>("browse")).engines;
  } else list.value = engines;
  const id =
    list.value.find((e) => available(e) && e.id === engine.value)?.id ||
    list.value.find(available)?.id ||
    "";
  await load(id, id === engine.value ? keep : undefined);
}
async function connect() {
  const d = await invoke<SessionInfo>("pair", {
    remember: remember.value,
    address: address.value.trim(),
    code: code.value.trim(),
    pem: pem.value.trim(),
  });
  // Never carry a demo thread ID into the first live history request.
  clear();
  device.value = d.id;
  live.value = d.address;
  saved.value = !!d.saved;
  modal.value?.close();
  drawer.value = false;
  await refresh();
  if (remember.value && !saved.value && !error.value)
    error.value = "配对成功，但设备无法加密保存凭据。本次仅在进程内有效。";
}
async function leave() {
  await invoke("disconnect");
  clear();
  live.value = "";
  device.value = "";
  damaged.value = saved.value = remember.value = false;
  modal.value?.close();
  drawer.value = false;
  await refresh();
}
function parts(text: string) {
  return text.split(/(?:~~~|`{3})[^\n]*\n([\s\S]*?)(?:~~~|`{3})/);
}
onMounted(() =>
  run(async () => {
    if (isTauri()) {
      try {
        const info = await invoke<SessionInfo | null>("session_info");
        if (info) {
          live.value = info.address;
          device.value = info.id;
          saved.value = info.saved;
        }
      } catch (e) {
        damaged.value = true;
        modal.value?.showModal();
        throw e;
      }
    }
    await refresh();
  }),
);
</script>
<template>
  <div class="shell" :class="{ drawer }">
    <div class="shade" @click="drawer = false"></div>
    <aside>
      <div class="brand">
        <img src="../mark.svg" alt="" />TapMyAgent <small>PREVIEW</small
        ><button class="mobile" @click="drawer = false"><X /></button>
      </div>
      <div class="tabs">
        <button
          v-for="e in list"
          :key="e.id"
          :disabled="busy || !available(e)"
          :class="{ active: e.id === engine }"
          @click="run(() => load(e.id))"
        >
          {{ e.name }}<span v-if="!available(e)"> · 不可用</span>
        </button>
      </div>
      <label class="search"
        ><Search /><input v-model="query" placeholder="搜索会话或项目" /><button
          v-if="query"
          @click="query = ''"
        >
          <X /></button
      ></label>
      <div class="caption">
        最近会话 <span>{{ filtered.length }}</span>
      </div>
      <nav>
        <button
          v-for="t in filtered"
          :key="t.id"
          :class="{ chosen: t.id === selected?.id }"
          :disabled="busy"
          @click="run(() => read(t))"
        >
          <strong>{{ title(t) }}</strong><span><Folder />{{ project(t) }}</span>
        </button>
        <button v-if="more" class="more" :disabled="busy" @click="run(threads)">
          加载更多会话
        </button>
        <p v-if="!filtered.length && !busy">
          {{ query ? "没有匹配的会话" : "暂无可读会话" }}
        </p>
      </nav>
      <button class="server" :disabled="busy" @click="modal?.showModal()">
        <Monitor />
        <div>
          <strong>{{ live ? "已配对网关" : "离线示例" }}</strong><span>{{
            live || "连接 Mac 网关"
          }}</span>
        </div>
        <ChevronRight />
      </button>
    </aside>
    <section>
      <header>
        <button class="mobile" aria-label="会话列表" @click="drawer = true">
          <Menu />
        </button>
        <div>
          <strong>{{ selected ? title(selected) : "会话浏览" }}</strong><span
            >{{ current?.name }}
            {{ selected ? " / " + project(selected) : "" }}</span
          >
        </div>
        <button
          class="icon"
          title="刷新会话"
          :disabled="busy"
          @click="run(refresh)"
        >
          <RefreshCw :class="{ spin: busy }" />
        </button>
        <button class="primary" :disabled="busy" @click="modal?.showModal()">
          <Plug />{{ live ? "管理" : "连接网关" }}
        </button>
      </header>
      <div v-if="error" class="error"><TriangleAlert />{{ error }}</div>
      <main>
        <div class="paper">
          <div class="label">
            <BookOpen />{{
              live ? "网关会话 · 文本摘要" : "示例会话 · 未连接网关"
            }}
          </div>
          <button
            v-if="older"
            class="more"
            :disabled="busy"
            @click="run(historyPage)"
          >
            加载更早的对话
          </button>
          <article v-for="(m, i) in chat" :key="i" :class="{ mine: m.user }">
            <b v-if="!m.user"><Terminal />{{ current?.name }}</b>
            <template v-for="(part, j) in parts(m.text)" :key="j">
              <pre v-if="j % 2">{{ part.trimEnd() }}</pre>
              <div v-else>{{ part.trim() }}</div></template
            >
          </article>
          <p v-if="!chat.length">
            {{
              busy ? "正在读取…" : !engine ? "暂无可用引擎" : "暂无可显示的文字"
            }}
          </p>
        </div>
      </main>
      <footer>
        <LockKeyhole />只读预览 · {{ chat.length }} 条消息<button
          title="跳至底部"
          @click="
            $el.querySelector('main').scrollTo({ top: 1e9, behavior: 'smooth' })
          "
        >
          <ArrowDown />
        </button>
      </footer>
    </section>
    <dialog
      ref="modal"
      @close="
        code = '';
        pem = '';
      "
      @cancel="busy && $event.preventDefault()"
    >
      <div class="heading">
        {{ live ? "已配对网关" : "连接 Mac 网关"
        }}<button :disabled="busy" @click="modal?.close()"><X /></button>
      </div>
      <p v-if="!isTauri()">浏览器仅展示离线示例。请在 Tauri 应用中连接网关。</p>
      <template v-else-if="damaged"
        ><p>无法读取已保存的配对。请在 Mac 上核对旧设备授权。</p>
        <button class="primary" :disabled="busy" @click="run(leave)">
          移除本地凭据
        </button>
      </template>
      <template v-else-if="live"
        ><p>{{ live }}<br />{{ device }}</p>
        <p>
          {{
            saved ? "已在 Android 加密保存。" : "凭据仅在本次进程有效。"
          }}断开将清除本地凭据。请在 Mac 上撤销不再使用的设备授权。
        </p>
        <button class="primary" :disabled="busy" @click="run(leave)">
          断开并返回示例
        </button></template
      >
      <form v-else @submit.prevent="run(connect)">
        <p>只读码仅能查看 AGY。查看 Codex 需要操作码，应用只会读取历史。</p>
        <label
          >网关地址<input
            v-model="address"
            required
            placeholder="wss://mac.local:8393"
        /></label>
        <label
          >一次性配对码<input
            type="password"
            v-model="code"
            autocomplete="off"
            required
            placeholder="32 位配对码"
        /></label>
        <label
          >自签名公开证书（可选）<textarea
            v-model="pem"
            placeholder="粘贴可信 Mac 的 mac-public.pem 内容，切勿粘贴私钥"
          ></textarea>
        </label>
        <label v-if="android" class="remember"
          ><input
            type="checkbox"
            v-model="remember"
          />在此设备加密保存配对，启动时重连</label
        >
        <div v-if="error" class="error">{{ error }}</div>
        <button class="primary" :disabled="busy">
          {{ busy ? "正在连接…" : "配对并读取会话" }}
        </button>
      </form>
    </dialog>
  </div>
</template>
