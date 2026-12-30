<script setup lang="ts">
import { ref, computed, onMounted, shallowRef } from "vue";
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
  ArrowUp,
  TriangleAlert,
} from "lucide-vue-next";
import { engines, examples, type Thread, type Engine } from "./demo";
import {
  decode,
  distinct,
  prepend,
  catchUp,
  type Page,
  type Turn,
  type Timeline,
} from "./timeline";
import MessageBody from "./MessageBody.vue";
import { useMobile } from "./useMobile";
import { useReader } from "./useReader";
import { useRecovery } from "./useRecovery";
type SessionInfo = {
  address: string;
  id: string;
  role: string;
  saved: boolean;
};
const android = isTauri() && /Android/i.test(navigator.userAgent);
const revoked = ref(false),
  remember = ref(false),
  saved = ref(false),
  damaged = ref(false);
const more = ref<string>(),
  live = ref(""),
  query = ref(""),
  drawer = ref(false);
const { main, timeline, chat, unread, show, jump, scrolled, reset } =
  useReader();
const { busy, error, delay, retryable, run, retry } = useRecovery(
  () => !!live.value && !revoked.value,
  refresh,
  () => {
    revoked.value = true;
    clear();
    list.value = [];
    drawer.value = false;
  },
);
const modal = ref<HTMLDialogElement>(),
  address = ref("wss://"),
  code = ref(""),
  pem = ref(""),
  device = ref("");
const list = ref<Engine[]>(engines),
  engine = ref("codex"),
  rows = shallowRef<Thread[]>([]),
  selected = ref<Thread>();
useMobile(android, drawer, modal, busy);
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
function finishSearch(e: KeyboardEvent) {
  if (!e.isComposing) (e.target as HTMLInputElement).blur();
}
function clear() {
  more.value = undefined;
  rows.value = [];
  selected.value = undefined;
  query.value = "";
  reset();
}
function page(id: string, cursor?: string) {
  return invoke<Page<Thread>>("browse", { engine: id, cursor });
}
async function threads() {
  const next = await page(engine.value, more.value);
  rows.value = distinct([...rows.value, ...next.data]);
  more.value =
    next.nextCursor === more.value ? undefined : next.nextCursor || undefined;
}
async function history(
  id: string,
  t: Thread,
  cursor?: string,
): Promise<Timeline> {
  if (!live.value)
    return {
      rows: [
        {
          id: t.id,
          messages: examples[+t.id].slice(3).map((text, i) => ({
            key: t.id + ":" + i,
            user: i % 2 === 0,
            text,
          })),
        },
      ],
    };
  return decode(
    await invoke<Page<Turn>>("browse", { engine: id, thread: t.id, cursor }),
  );
}
async function historyPage() {
  if (!selected.value || !timeline.value.cursor) return;
  const earlier = await history(
    engine.value,
    selected.value,
    timeline.value.cursor,
  );
  await show(prepend(timeline.value, earlier), "older");
}
async function read(t: Thread) {
  if (t.id === selected.value?.id) {
    drawer.value = false;
    return;
  }
  const next = await history(engine.value, t);
  reset();
  selected.value = t;
  drawer.value = false;
  await show(next, live.value ? "first" : "demo");
}
async function load(id: string, keep = false, catalog = list.value) {
  const same = keep && id === engine.value;
  const result: Page<Thread> = live.value
    ? await page(id)
    : {
        data: examples
          .map(([type, name, cwd], i) => ({ type, name, cwd, id: String(i) }))
          .filter((t) => t.type === id),
      };
  const next = distinct(result.data);
  const retaining = same && !!result.nextCursor && rows.value.length > 0;
  const combined = retaining ? distinct([...next, ...rows.value]) : next;
  const retained = same && combined.find((t) => t.id === selected.value?.id);
  const first = retained || combined[0];
  // Publish the new view only when its history is ready. A failed read must
  // leave the previous thread and its pagination cursors intact.
  if (!selected.value) {
    // A missing or unreadable first thread must not hide the rest of the list.
    list.value = catalog;
    engine.value = id;
    rows.value = combined;
    more.value = result.nextCursor || undefined;
  }
  let fresh: Timeline = first ? await history(id, first) : { rows: [] };
  if (retained && live.value) {
    fresh = await catchUp(timeline.value, fresh, (cursor) =>
      history(id, retained, cursor),
    );
  }
  if (!same) query.value = "";
  list.value = catalog;
  engine.value = id;
  rows.value = combined;
  if (!retaining) more.value = result.nextCursor || undefined;
  selected.value = first;
  if (!keep) drawer.value = false;
  if (!retained) reset();
  await show(fresh, !live.value ? "demo" : retained ? "refresh" : "first");
}
async function refresh() {
  const catalog = live.value
    ? (await invoke<{ engines: Engine[] }>("browse")).engines
    : engines;
  const active = catalog.find((e) => e.id === engine.value);
  if (selected.value && active?.status === "offline") {
    list.value = catalog;
    throw {
      kind: "transient",
      message: active.name + " 暂时离线，已保留当前会话",
    };
  }
  const id =
    (active && available(active) ? active.id : undefined) ||
    catalog.find(available)?.id;
  if (!id) {
    clear();
    list.value = catalog;
    engine.value = "";
    return;
  }
  await load(id, true, catalog);
}
async function connect() {
  const ok = await run(async () => {
    const d = await invoke<SessionInfo>("pair", {
      remember: remember.value,
      address: address.value.trim(),
      code: code.value.trim(),
      pem: pem.value.trim(),
    });
    // Never carry a demo thread ID into the first live history request.
    clear();
    list.value = [];
    device.value = d.id;
    live.value = d.address;
    saved.value = !!d.saved;
    modal.value?.close();
    drawer.value = false;
  });
  if (!ok) return;
  await run(refresh);
  if (remember.value && !saved.value && !error.value)
    error.value = "配对成功，但设备无法加密保存凭据。本次仅在进程内有效。";
}
async function leave() {
  await invoke("disconnect");
  clear();
  live.value = "";
  revoked.value = false;
  device.value = "";
  damaged.value = saved.value = remember.value = false;
  modal.value?.close();
  drawer.value = false;
  await refresh();
}
onMounted(() =>
  run(async () => {
    if (isTauri()) {
      try {
        const info = await invoke<SessionInfo | null>("session_info");
        if (info) {
          list.value = [];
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
        ><button
          class="mobile"
          aria-label="收起会话列表"
          @click="drawer = false"
        >
          <X />
        </button>
      </div>
      <div class="tabs">
        <button
          v-for="e in list"
          :key="e.id"
          :disabled="busy || !available(e)"
          :class="{ active: e.id === engine }"
          @click="e.id !== engine && run(() => load(e.id))"
        >
          {{ e.name }}<span v-if="!available(e)"> · 不可用</span>
        </button>
      </div>
      <label class="search"
        ><Search /><input
          v-model="query"
          type="search"
          enterkeyhint="search"
          @keydown.enter="finishSearch"
          placeholder="搜索会话或项目" /><button
          v-if="query"
          aria-label="清空搜索"
          @click="query = ''"
        >
          <X /></button
      ></label>
      <div class="caption">
        最近会话 <span>{{ filtered.length }}</span>
      </div>
      <div v-if="error && drawer" class="error" role="status">
        {{ error
        }}<button v-if="retryable" :disabled="busy" @click="retry">重试</button>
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
          :disabled="busy || revoked"
          @click="run(refresh)"
        >
          <RefreshCw :class="{ spin: busy }" />
        </button>
        <button class="primary" :disabled="busy" @click="modal?.showModal()">
          <Plug />{{ live ? "管理" : "连接网关" }}
        </button>
      </header>
      <div v-if="error && !drawer" class="error" role="status">
        <TriangleAlert />
        <div>
          {{ error }}<small v-if="delay"> · {{ delay }} 秒后重试</small>
        </div>
        <button v-if="retryable" :disabled="busy" @click="retry">
          立即重试
        </button>
      </div>
      <main ref="main" @scroll.passive="scrolled" :aria-busy="busy">
        <div class="paper" :key="engine + '/' + (selected?.id ?? '')">
          <div class="label">
            <BookOpen />{{
              live ? "网关会话 · 文本摘要" : "示例会话 · 未连接网关"
            }}
          </div>
          <button
            v-if="timeline.cursor"
            class="more"
            :disabled="busy"
            @click="run(historyPage)"
          >
            加载更早的对话
          </button>
          <article
            v-for="m in chat"
            :key="m.key"
            v-memo="[m, current?.name]"
            :class="{ mine: m.user }"
          >
            <b v-if="!m.user"><Terminal />{{ current?.name }}</b>
            <MessageBody :text="m.text" />
          </article>
          <p v-if="!chat.length">
            {{
              busy ? "正在读取…" : !engine ? "暂无可用引擎" : "暂无可显示的文字"
            }}
          </p>
        </div>
      </main>
      <footer>
        <button title="跳至顶部" aria-label="跳至顶部" @click="jump(false)">
          <ArrowUp />
        </button>
        <div><LockKeyhole />只读预览 · {{ chat.length }} 条消息</div>
        <button
          title="跳至底部"
          aria-label="跳至底部"
          :class="{ unread }"
          @click="jump(true)"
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
      <div v-if="error && (live || damaged)" class="error">{{ error }}</div>
      <div class="heading">
        {{ live ? "已配对网关" : "连接 Mac 网关"
        }}<button aria-label="关闭" :disabled="busy" @click="modal?.close()">
          <X />
        </button>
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
      <form v-else @submit.prevent="connect">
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
