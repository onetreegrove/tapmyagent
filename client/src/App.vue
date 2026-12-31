<script setup lang="ts">
import { ref, computed, onMounted, nextTick, shallowRef, watch } from "vue";
import { Channel, invoke, isTauri } from "@tauri-apps/api/core";
import {
  AtSign,
  FileDiff,
  Cpu,
  ChevronDown,
  ListChecks,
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
  Send,
  TriangleAlert,
} from "lucide-vue-next";
import { engines, examples, type Thread, type Engine } from "./demo";
import {
  decode,
  distinct,
  prepend,
  catchUp,
  update,
  type Page,
  type Turn,
  type Timeline,
} from "./timeline";
import Changes from "./Changes.vue";
import { useReferences } from "./useReferences";
import ModelPicker from "./ModelPicker.vue";
import PromptForm from "./PromptForm.vue";
import MessageBody from "./MessageBody.vue";
import { useMobile } from "./useMobile";
import { useReader } from "./useReader";
import { useRecovery } from "./useRecovery";
import { key, type Pending } from "./useTurn";
import { useTracks } from "./useTracks";
import { useTasks, attention, type Task } from "./useTasks";
import TaskList from "./TaskList.vue";
type OtherGateway = {
  profile: string;
  address: string;
  role: string;
  saved: boolean;
  pending: boolean;
};
const buildLabel = import.meta.env.VITE_ANDROID_BUILD || "PREVIEW";
const profile = ref(""),
  others = ref<OtherGateway[]>([]),
  adding = ref(false),
  removing = ref(false);
type SessionInfo = {
  profile: string;
  others: OtherGateway[];
  pending?: Omit<Pending, "profile">;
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
const { main, nearEnd, timeline, chat, unread, show, jump, scrolled, reset } =
  useReader();
const operator = ref(false);
const diffDialog = ref<HTMLDialogElement>();
const viewingChanges = ref(false);
const modelDialog = ref<HTMLDialogElement>();
const pickingModel = ref(false);
const taskDialog = ref<HTMLDialogElement>();
const agyDialog = ref<HTMLDialogElement>();
const action = ref<"stop" | "steer">("steer");
const instruction = ref("");
const validInstruction = computed(() => {
  const value = instruction.value.trim();
  return (
    !!value &&
    !value.includes("\0") &&
    new TextEncoder().encode(value).length <= 8192
  );
});
const interruptDialog = ref<HTMLDialogElement>();
const promptDialog = ref<HTMLDialogElement>();
const dismissDialog = ref<HTMLDialogElement>();
function revoke(message?: string) {
  revoked.value = true;
  if (message) error.value = message;
  clearTurn();
  clear();
  list.value = [];
  drawer.value = false;
  dismissDialog.value?.close();
  taskDialog.value?.close();
}
const {
  primary,
  anyRunning,
  tracking,
  operation,
  prompts,
  supplement,
  control,
  activeTicket,
  controlNote,
  answer,
  answering,
  observe,
  running,
  visible,
  replies,
  status,
  draft,
  selection,
  send,
  recover,
  pause,
  pauseTask,
  prioritize,
  dismiss,
  clearTurn,
  feedback,
  controlFeedback,
} = useTracks(
  () => ({
    profile: profile.value,
    engine: engine.value,
    thread: selected.value?.id ?? "",
    revision: timeline.value.inputRevision,
  }),
  nearEnd,
  () => jump(true),
  async (page) => {
    const latest = decode(page);
    const t = selected.value;
    if (
      engine.value === "codex" &&
      t?.status?.type === "active" &&
      ["completed", "failed", "interrupted"].includes(
        latest.rows.at(-1)?.status ?? "",
      )
    ) {
      // The task summary predates the terminal snapshot. Sending still
      // checks the authoritative thread state on the new socket.
      selected.value = { ...t, status: { type: "idle" } };
    }
    await show(update(timeline.value, latest), "refresh");
  },
  revoke,
);
const { busy, error, delay, retryable, run, retry } = useRecovery(
  () => !!live.value && !revoked.value && !running.value,
  refresh,
  revoke,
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
useMobile(
  android,
  drawer,
  [
    modal,
    dismissDialog,
    promptDialog,
    interruptDialog,
    agyDialog,
    taskDialog,
    modelDialog,
    diffDialog,
  ],
  busy,
);
const current = computed(() => list.value.find((e) => e.id === engine.value));
const { tasks, opened, loading, issues, refreshTasks, known } = useTasks(
  () => (live.value && !revoked.value ? profile.value : ""),
  list,
  tracking,
  revoke,
);
const taskError = ref("");
const needsAction = computed(() => tasks.value.filter(attention).length);
watch([selected, tracking], () => {
  if (selected.value) {
    const id = key({ engine: engine.value, thread: selected.value.id });
    if (tracking.value.some((t) => key(t.op) === id))
      known.set(id, selected.value);
  }
});
function showTasks() {
  taskError.value = "";
  opened.value = true;
  taskDialog.value?.showModal();
}
const composer = computed(() => {
  const e = current.value;
  if (
    !live.value ||
    !operator.value ||
    !selected.value ||
    e?.status !== "online"
  )
    return false;
  if (e.id === "codex") return e.capabilities.includes("runtime.full");
  return (
    e.id === "agy" &&
    ["thread.watch", "message.submit", "message.receipt"].every((c) =>
      e.capabilities.includes(c),
    )
  );
});
const activeTurn = computed(() => {
  const row = timeline.value.rows.at(-1);
  return composer.value &&
    (engine.value === "codex" ||
      current.value?.capabilities.includes("desktop.control")) &&
    row?.status === "inProgress"
    ? row.id
    : undefined;
});
watch(
  activeTicket,
  () => {
    agyDialog.value?.close();
    instruction.value = "";
  },
  { flush: "sync" },
);
function openControl(kind: "steer" | "stop") {
  action.value = kind;
  agyDialog.value?.showModal();
}
const prompt = computed(() =>
  visible.value ? (prompts.value[0] ?? supplement.value) : undefined,
);
watch(
  () => prompt.value?.key,
  () => {
    promptDialog.value?.close();
    interruptDialog.value?.close();
  },
  { flush: "sync" },
);
async function showRequest(promptKey: string) {
  prioritize(promptKey);
  await nextTick();
  if (
    prompt.value?.key === promptKey &&
    !document.querySelector("dialog[open]")
  )
    promptDialog.value?.showModal();
}
const writable = computed(
  () =>
    composer.value &&
    !activeTurn.value &&
    (engine.value === "agy"
      ? !!timeline.value.inputRevision && !timeline.value.historyPartial
      : selected.value?.canAcceptDirectInput !== false &&
        !["active", "systemError"].includes(
          selected.value?.status?.type ?? "",
        )),
);
const canChoose = computed(
  () =>
    current.value?.capabilities.includes(
      engine.value === "agy" ? "desktop.models" : "model.select",
    ) ?? false,
);
const modelTarget = computed(() =>
  writable.value && !operation.value && selected.value
    ? key({ engine: engine.value, thread: selected.value.id })
    : "",
);
watch(modelTarget, () => {
  modelDialog.value?.close();
  pickingModel.value = false;
});
async function showModels() {
  pickingModel.value = true;
  await nextTick();
  if (pickingModel.value && modelTarget.value) modelDialog.value?.showModal();
}
const canInspect = computed(() => {
  const e = current.value;
  return (
    live.value &&
    operator.value &&
    selected.value &&
    e &&
    e.protocol === "agent-v1" &&
    (e.id === "codex"
      ? e.status === "online" && e.capabilities.includes("runtime.full")
      : e.id === "agy" &&
        ["online", "history"].includes(e.status) &&
        e.capabilities.includes("desktop.inspect"))
  );
});
watch([engine, () => selected.value?.id, canInspect], () => {
  diffDialog.value?.close();
  viewingChanges.value = false;
});
const {
  editor,
  context: fileTarget,
  paths,
  hint,
  locate,
  start: startPath,
  choose: choosePath,
  close: closePaths,
} = useReferences(
  () => {
    if (
      !modelTarget.value ||
      busy.value ||
      error.value ||
      !selected.value ||
      !current.value?.capabilities.includes(
        engine.value === "agy" ? "input.paths" : "input.files",
      )
    )
      return;
    return {
      profile: profile.value,
      engine: engine.value,
      thread: selected.value.id,
    };
  },
  draft,
  revoke,
);
const rendered = computed(() => {
  const op = operation.value;
  if (!op || !visible.value) return chat.value;
  // Reopening a running AGY conversation can also load injected steps
  // in the history page. Render each of those only once, in stream order.
  const injected = new Set(
    replies.value.filter((p) => p.user).map((p) => p.turn),
  );
  const rows = injected.size
    ? timeline.value.rows.filter((r) => !injected.has(r.id))
    : timeline.value.rows;
  if (op.observing)
    return rows.flatMap((r) =>
      r.id === op.turnId && replies.value.length
        ? r.messages.filter((m) => m.user)
        : r.messages,
    );
  return rows
    .filter((r) =>
      op.engine === "agy"
        ? r.id !== op.turnId || r.messages[0]?.text !== op.text
        : r.id !== op.turnId && (!op.clientId || r.clientId !== op.clientId),
    )
    .flatMap((r) => r.messages);
});
function submit() {
  if (!busy.value && !error.value && writable.value && !operation.value)
    void send();
}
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
  return invoke<Page<Thread>>("browse", {
    profile: profile.value,
    engine: id,
    cursor,
  });
}
async function threads() {
  const next = await page(engine.value, more.value);
  if (revoked.value) return;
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
    await invoke<Page<Turn>>("browse", {
      profile: profile.value,
      engine: id,
      thread: t.id,
      cursor,
    }),
  );
}
async function historyPage() {
  if (!selected.value || !timeline.value.cursor) return;
  const earlier = await history(
    engine.value,
    selected.value,
    timeline.value.cursor,
  );
  if (revoked.value) return;
  await show(prepend(timeline.value, earlier), "older");
}
async function read(t: Thread) {
  if (t.id === selected.value?.id) {
    drawer.value = false;
    return;
  }
  const next = await history(engine.value, t);
  if (revoked.value) return;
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
  if (revoked.value) return;
  const next = distinct(result.data);
  const retaining = same && !!result.nextCursor && rows.value.length > 0;
  const combined = retaining ? distinct([...next, ...rows.value]) : next;
  const retained = same && combined.find((t) => t.id === selected.value?.id);
  const restoreId =
    !selected.value && id === operation.value?.engine
      ? operation.value?.thread
      : undefined;
  const first =
    retained || combined.find((t) => t.id === restoreId) || combined[0];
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
  if (revoked.value) return;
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
// Open by exact engine and thread, including entries beyond the first
// page. Never attach to a different conversation as a fallback.
async function openTask(task: Task, inputOnly?: boolean) {
  if (busy.value || !opened.value) return;
  const id = task.engine,
    thread = task.thread;
  taskError.value = "";
  const ok = await run(async () => {
    const same = engine.value === id;
    if (same && selected.value?.id === thread.id && visible.value) return;
    const [latest, first] = await Promise.all([
      history(id, thread),
      same ? undefined : page(id),
    ]);
    if (revoked.value || !opened.value) return;
    const base = first?.data ?? rows.value;
    if (first) more.value = first.nextCursor ?? undefined;
    query.value = "";
    engine.value = id;
    rows.value = distinct([thread, ...base]);
    selected.value = thread;
    reset();
    await show(latest, "first");
  });
  if (!ok) {
    taskError.value = error.value;
    return;
  }
  if (
    !opened.value ||
    revoked.value ||
    selected.value?.id !== thread.id ||
    engine.value !== id
  )
    return;
  taskDialog.value?.close();
  drawer.value = false;
  if (!visible.value && activeTurn.value) void observe(activeTurn.value);
  if (visible.value && !running.value) void recover();
  if (visible.value && (task.approval || task.input)) {
    const op = operation.value;
    // A summary flag is only a hint. Open a real card received for
    // this subscription, and only while the chosen session is still visible.
    const match = () =>
      prompts.value.find(
        (p) =>
          inputOnly === undefined || (p.card.kind === "input") === inputOnly,
      );
    const reveal = () => {
      const item = match();
      if (
        item &&
        visible.value &&
        operation.value === op &&
        !document.querySelector("dialog[open]")
      )
        void showRequest(item.key);
    };
    if (match()) reveal();
    else {
      const stop = watch(
        [match, visible, running],
        () => {
          if (match() || !visible.value || !running.value) {
            stop();
            reveal();
          }
        },
        { flush: "post" },
      );
      window.setTimeout(stop, 5000);
    }
  }
  if (!visible.value && !activeTurn.value) void refreshTasks();
}

async function refresh() {
  const catalog = live.value
    ? (
        await invoke<{ engines: Engine[] }>("browse", {
          profile: profile.value,
        })
      ).engines
    : engines;
  const preferred =
    !selected.value && operation.value ? operation.value.engine : engine.value;
  const active = catalog.find((e) => e.id === preferred);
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
const connectionStatus = ref("");
function activate(info: SessionInfo | null, keepDrafts = true) {
  clearTurn(keepDrafts);
  clear();
  list.value = [];
  engine.value = "codex";
  revoked.value = damaged.value = false;
  profile.value = info?.profile ?? "";
  others.value = info?.others ?? [];
  operator.value = info?.role === "operator";
  device.value = info?.id ?? "";
  live.value = info?.address ?? "";
  saved.value = !!info?.saved;
  primary.operation.value = info?.pending
    ? { ...info.pending, profile: info.profile }
    : undefined;
  drawer.value = false;
  adding.value = false;
  instruction.value = "";
  modal.value?.close();
}
async function reloadGateway() {
  await refresh();
  if (primary.operation.value && !anyRunning.value) void recover();
}
function addGateway() {
  if (busy.value || anyRunning.value) return;
  address.value = "wss://";
  remember.value = false;
  adding.value = true;
}
async function connect() {
  const ok = await run(async () => {
    connectionStatus.value = "正在连接网关…";
    const progress = new Channel<string>();
    progress.onmessage = (message) => {
      connectionStatus.value = message;
    };
    const info = await invoke<SessionInfo>("pair", {
      progress,
      request: {
        profile: profile.value || null,
        remember: remember.value,
        address: address.value.trim(),
        code: code.value.trim(),
        pem: pem.value.trim(),
      },
    });
    activate(info);
  });
  if (!ok) return;
  await run(reloadGateway);
  if (remember.value && !saved.value && !error.value)
    error.value = "配对成功，但设备无法加密保存凭据。本次仅在进程内有效。";
}
async function switchTo(destination: string) {
  if (anyRunning.value) return;
  if (
    await run(async () => {
      activate(
        await invoke<SessionInfo>("switch_gateway", {
          profile: profile.value,
          destination,
        }),
      );
    })
  )
    await run(reloadGateway);
}
async function leave() {
  // Only the read can be retried. A second disconnect would remove the
  // next pairing if its gateway were temporarily unreachable.
  const removed = await run(async () => {
    const info = await invoke<SessionInfo | null>("disconnect", {
      profile: profile.value || null,
    });
    activate(info, false);
    remember.value = false;
  });
  if (removed) await run(reloadGateway);
}
onMounted(() =>
  run(async () => {
    if (isTauri()) {
      try {
        const info = await invoke<SessionInfo | null>("session_info");
        if (info) activate(info);
      } catch (e) {
        damaged.value = true;
        modal.value?.showModal();
        throw e;
      }
    }
    await reloadGateway();
  }),
);
</script>
<template>
  <div class="shell" :class="{ drawer }">
    <div class="shade" @click="drawer = false"></div>
    <aside>
      <div class="brand">
        <img src="../mark.svg" alt="" />TapMyAgent
        <small>{{ buildLabel }}</small><button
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
            >{{
              others.length
                ? live.replace("wss://", "").replace(/\/$/, "") + " · "
                : ""
            }}{{ current?.name }}
            {{ selected ? " / " + project(selected) : "" }}</span
          >
        </div>
        <button
          v-if="live && !revoked"
          class="icon task-button"
          :class="{ attention: needsAction }"
          title="任务列表"
          :aria-label="
            '任务列表，' +
            needsAction +
            ' 条待处理，' +
            tasks.length +
            ' 个会话'
          "
          @click="showTasks"
        >
          <ListChecks /><small v-if="tasks.length">{{
            tasks.length > 99 ? "99+" : tasks.length
          }}</small>
        </button>
        <button
          class="icon"
          title="刷新会话"
          :disabled="busy || revoked || running"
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
      <div v-if="timeline.historyPartial" class="error" role="status">
        AGY 最新消息可能不完整，请稍后刷新。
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
            v-for="m in rendered"
            :key="m.key"
            v-memo="[m, current?.name]"
            :class="{ mine: m.user }"
          >
            <b v-if="!m.user"><Terminal />{{ current?.name }}</b>
            <MessageBody :text="m.text" />
          </article>
          <template v-if="visible && operation">
            <article v-if="!operation.observing" class="mine outgoing">
              <div>{{ operation.text }}</div>
            </article>
            <article
              v-for="part in replies"
              :key="part.id"
              :class="part.user ? 'mine' : 'stream'"
            >
              <b v-if="!part.user"><Terminal />{{ current?.name }}</b
              ><MessageBody :text="part.text" />
            </article>
          </template>
          <p v-if="!chat.length && !visible">
            {{
              busy ? "正在读取…" : !engine ? "暂无可用引擎" : "暂无可显示的文字"
            }}
          </p>
        </div>
      </main>
      <div
        class="turn-status"
        :class="{ controllable: activeTicket || prompt?.card.kind === 'steer' }"
        v-if="operation"
        role="status"
      >
        <div>
          {{
            visible
              ? ""
              : operation.engine === "agy"
                ? "其他 AGY 会话 · "
                : "其他 Codex 会话 · "
          }}{{
            prompts.length
              ? prompt?.card.kind === "input"
                ? "等待补充输入"
                : "有待处理请求"
              : status || "有待核对消息"
          }}
          <div v-if="visible && operation.selection" class="requested-model">
            指定 · {{ operation.selection.model }}
            {{ operation.selection.effort }}
          </div>
          <div v-if="controlNote">{{ controlNote }}</div>
        </div>
        <template v-if="activeTicket">
          <button class="primary steer" @click="openControl('steer')">
            追加指令
          </button>
          <button class="stop" @click="openControl('stop')">停止本轮</button>
        </template>
        <button
          :class="prompt.card.kind === 'steer' ? 'steer' : 'primary review'"
          v-if="prompt"
          :disabled="answering"
          @click="promptDialog?.showModal()"
        >
          {{
            prompt.card.kind === "steer"
              ? "补充输入"
              : prompt.card.kind === "input"
                ? "填写答案"
                : "查看审批"
          }}{{ prompts.length > 1 ? " (" + prompts.length + ")" : "" }}
        </button>
        <button
          v-if="prompt?.card.kind === 'steer'"
          class="stop"
          :disabled="answering"
          @click="interruptDialog?.showModal()"
        >
          中断本轮
        </button>
        <button v-if="!visible" @click="showTasks">查看任务</button>
        <button v-else-if="running" @click="pause">暂停跟踪</button>
        <template v-else>
          <button :disabled="busy" @click="recover">核对结果</button>
          <button @click="dismissDialog?.showModal()">移除</button>
        </template>
      </div>
      <div
        v-else-if="feedback"
        role="status"
        :class="controlFeedback ? 'control-feedback' : 'error'"
      >
        {{ feedback }}
      </div>
      <div class="turn-status" v-if="activeTurn && !visible">
        {{ current?.name }} 正在运行<button
          class="primary observe"
          :disabled="busy || !!error"
          @click="observe(activeTurn)"
        >
          接入本轮
        </button>
      </div>
      <div v-if="hint || paths.length" class="paths">
        <div class="path-title">
          {{ hint || "引用项目路径"
          }}<button aria-label="关闭路径建议" @click="closePaths"><X /></button>
        </div>
        <div class="path-options">
          <button
            v-for="path in paths"
            :key="path"
            @mousedown.prevent
            @click="choosePath(path)"
          >
            {{ path }}
          </button>
        </div>
      </div>
      <form
        v-if="composer && !operation && !activeTurn"
        class="composer"
        @submit.prevent="submit"
      >
        <textarea
          v-model="draft"
          ref="editor"
          @input="locate"
          @compositionend="locate"
          @click="locate"
          @keyup.left="locate"
          @keyup.right="locate"
          @keyup.up="locate"
          @keyup.down="locate"
          @keydown.esc="closePaths"
          rows="2"
          :aria-label="'发送给 ' + current?.name"
          :disabled="!writable"
          :placeholder="writable ? '继续此会话…' : '会话不可输入，请稍后刷新'"
          @keydown.ctrl.enter.prevent="!$event.isComposing && submit()"
          @keydown.meta.enter.prevent="!$event.isComposing && submit()"
        ></textarea>
        <button
          type="submit"
          class="primary"
          aria-label="发送"
          :disabled="busy || running || !writable || !draft.trim() || !!error"
        >
          <Send />
        </button>
      </form>
      <footer>
        <button title="跳至顶部" aria-label="跳至顶部" @click="jump(false)">
          <ArrowUp />
        </button>
        <button
          v-if="fileTarget"
          title="引用项目路径"
          aria-label="引用项目路径"
          @click="startPath"
        >
          <AtSign />
        </button>
        <button
          v-if="modelTarget && (canChoose || selection)"
          class="model-button"
          :aria-label="
            '选择模型 · ' +
            (selection?.model ?? (engine === 'agy' ? '桌面默认' : '沿用会话'))
          "
          :disabled="busy || !!error"
          aria-haspopup="dialog"
          @click="showModels"
        >
          <Cpu /><span>{{
            selection
              ? [selection.model, selection.effort].filter(Boolean).join(" · ")
              : engine === "agy"
                ? "桌面默认"
                : "沿用会话"
          }}</span
          ><ChevronDown />
        </button>
        <div v-else>
          <LockKeyhole v-if="!composer" />{{
            composer ? current?.name : "只读预览"
          }}
          ·
          {{
            rendered.length +
            (visible ? (operation?.observing ? 0 : 1) + replies.length : 0)
          }}
          条消息
        </div>
        <button
          v-if="canInspect"
          class="changes-button"
          :disabled="busy"
          aria-label="查看会话变更"
          title="查看会话变更"
          @click="
            viewingChanges = true;
            diffDialog?.showModal();
          "
        >
          <FileDiff />
        </button>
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
      ref="diffDialog"
      class="diff-sheet"
      aria-labelledby="changes-title"
      @close="viewingChanges = false"
    >
      <Changes
        v-if="viewingChanges && selected"
        :profile="profile"
        :engine="engine"
        :thread="selected.id"
        :title="title(selected)"
        @close="diffDialog?.close()"
        @revoke="revoke"
      />
    </dialog>
    <dialog
      ref="modelDialog"
      aria-labelledby="model-title"
      @close="pickingModel = false"
    >
      <ModelPicker
        v-if="pickingModel"
        :profile="profile"
        :engine="engine"
        :enabled="canChoose"
        :selection="selection"
        :desktop-model="timeline.desktopModel"
        @revoke="revoke"
        @cancel="modelDialog?.close()"
        @apply="
          selection = $event;
          modelDialog?.close();
        "
      />
    </dialog>
    <dialog
      ref="taskDialog"
      class="task-sheet"
      aria-labelledby="task-title"
      @close="opened = false"
      @cancel="busy && $event.preventDefault()"
    >
      <TaskList
        v-if="opened"
        :tasks="tasks"
        :loading="loading"
        :issues="issues"
        :operator="operator"
        :busy="busy"
        :error="taskError"
        @refresh="refreshTasks"
        @select="openTask"
        @pause="pauseTask"
        @close="taskDialog?.close()"
      />
    </dialog>
    <dialog
      ref="promptDialog"
      class="prompt-sheet"
      aria-labelledby="promptTitle"
    >
      <div v-if="visible && prompts.length > 1" class="request-tabs">
        <button
          v-for="(item, index) in prompts"
          :key="item.key"
          :disabled="answering"
          :aria-pressed="item.key === prompt?.key"
          @click="showRequest(item.key)"
        >
          {{ index + 1 }} · {{ item.card.kind === "input" ? "输入" : "审批" }}
        </button>
      </div>
      <PromptForm
        v-if="prompt && selected"
        :key="prompt.key"
        :prompt="prompt"
        :title="title(selected)"
        :sending="answering"
        :answer="answer"
        @close="promptDialog?.close()"
      />
    </dialog>
    <dialog ref="interruptDialog" aria-labelledby="interruptTitle">
      <template v-if="prompt?.card.kind === 'steer' && selected">
        <div id="interruptTitle" class="heading">中断 Codex 本轮？</div>
        <p>{{ title(selected) }}</p>
        <p>这会请求 Mac 停止当前轮次。已经执行的命令和文件修改不会撤销。</p>
        <div class="choices">
          <button @click="interruptDialog?.close()">取消</button>
          <button
            class="primary"
            data-choice="stop"
            :disabled="answering"
            @click="
              interruptDialog?.close();
              answer(prompt, 'interrupt', []);
            "
          >
            确认中断
          </button>
        </div>
      </template>
    </dialog>
    <dialog ref="agyDialog" aria-labelledby="agyTitle">
      <template v-if="activeTicket && selected">
        <div class="heading" id="agyTitle">
          {{ action === "stop" ? "停止 AGY 本轮？" : "向 AGY 追加指令" }}
        </div>
        <p>{{ title(selected) }}</p>
        <p v-if="action === 'stop'">
          AGY
          会在模型调用前后处理停止请求。当前回复可能完整输出，已执行的操作不会撤销。
        </p>
        <template v-else>
          <p>
            指令将在下一次模型调用前交给 AGY。如果本轮提前结束，指令将失效。
          </p>
          <textarea
            v-model="instruction"
            aria-label="追加指令"
            placeholder="仅追加到当前轮次…"
            rows="3"
          ></textarea>
          <small v-if="instruction.trim() && !validInstruction" role="alert"
            >请填写不超过 8192 字节的纯文本</small
          >
        </template>
        <div class="choices">
          <button @click="agyDialog?.close()">取消</button>
          <button
            class="primary"
            :data-choice="action"
            :disabled="action === 'steer' && !validInstruction"
            @click="
              control(
                activeTicket,
                action,
                action === 'steer' ? instruction.trim() : undefined,
              )
            "
          >
            {{ action === "stop" ? "确认停止" : "发送指令" }}
          </button>
        </div>
      </template>
    </dialog>
    <dialog ref="dismissDialog">
      <div class="heading">移除本地发送记录？</div>
      <p>
        请先在 Mac 上核对消息。移除后不会取消桌面任务，重复发送可能创建新一轮。
      </p>
      <form method="dialog" class="choices">
        <button>取消</button
        ><button class="primary" @click="dismiss">确认移除</button>
      </form>
    </dialog>
    <dialog
      ref="modal"
      @close="
        adding = false;
        removing = false;
        code = '';
        pem = '';
      "
      @cancel="busy && $event.preventDefault()"
    >
      <div v-if="error && (live || damaged) && !adding" class="error">
        {{ error }}
      </div>
      <div class="heading">
        {{ adding ? "添加 Mac 网关" : live ? "管理网关" : "连接 Mac 网关"
        }}<button aria-label="关闭" :disabled="busy" @click="modal?.close()">
          <X />
        </button>
      </div>
      <p v-if="!isTauri()">浏览器仅展示离线示例。请在 Tauri 应用中连接网关。</p>
      <template v-else-if="damaged"
        ><p>
          无法读取已保存的配对。移除将清除本机所有配对和待核对记录，请先在各台
          Mac 上核对。
        </p>
        <button class="primary" :disabled="busy || anyRunning" @click="leave()">
          移除本地凭据
        </button>
      </template>
      <template v-else-if="live && !adding">
        <p class="gateway-active">
          <strong>{{ live }}</strong>
          当前网关 · {{ operator ? "可操作" : "只读" }} ·
          {{ saved ? "已加密保存" : "临时连接" }}<br />设备 {{ device }}
        </p>
        <p v-if="!saved">未保存的配对在应用进程结束后失效。</p>
        <p v-if="anyRunning">
          请先在任务列表暂停跟踪，再添加、切换或移除网关。
        </p>
        <p v-if="primary.operation.value">
          切换会保留待核对消息。移除将清除此网关的发送记录，请先核对结果。
        </p>
        <div v-if="!removing" class="gateways">
          <span v-if="others.length">切换到</span>
          <button
            class="gateway-row"
            v-for="g in others"
            :key="g.profile"
            :disabled="busy || anyRunning"
            @click="switchTo(g.profile)"
          >
            <Monitor />
            <div>
              <strong>{{ g.address }}</strong><span
                >{{ g.role === "operator" ? "可操作" : "只读" }} ·
                {{ g.saved ? "加密保存" : "临时"
                }}{{ g.pending ? " · 待核对" : "" }}</span
              >
            </div>
            <ChevronRight />
          </button>
          <button
            class="add-gateway"
            :disabled="busy || anyRunning"
            @click="addGateway"
          >
            ＋ 添加网关
          </button>
        </div>
        <p v-if="removing" role="alert">
          移除
          {{ live }}
          的本地配对、草稿和待核对记录？桌面任务仍会继续，其他网关不受影响。
        </p>
        <p v-else>移除只清除本地记录。请在 Mac 上撤销不再使用的授权。</p>
        <button v-if="removing" :disabled="busy" @click="removing = false">
          取消
        </button>
        <button
          class="primary remove-current"
          :disabled="busy || anyRunning"
          @click="
            !removing && (others.length || primary.operation.value)
              ? (removing = true)
              : leave()
          "
        >
          {{
            removing
              ? "确认移除"
              : others.length
                ? "移除当前网关"
                : "断开并返回示例"
          }}
        </button></template
      >
      <form v-else @submit.prevent="connect">
        <button
          v-if="adding"
          type="button"
          :disabled="busy"
          @click="
            adding = false;
            code = '';
            pem = '';
          "
        >
          返回网关列表
        </button>
        <fieldset class="pair-fields" :disabled="busy">
          <p>
            只读码仅能查看 AGY。操作码允许向 Codex 和 AGY
            原会话发送消息，任务沿用 Mac 上的权限。
          </p>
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
            />加密保存配对和待核对的发送内容，启动时重连</label
          >
        </fieldset>
        <div v-if="busy" role="status" class="pair-status">
          {{ connectionStatus }}
        </div>
        <div v-else-if="error" class="error" role="alert">{{ error }}</div>
        <button class="primary" :disabled="busy">
          {{ busy ? "正在连接…" : "配对并读取会话" }}
        </button>
      </form>
    </dialog>
  </div>
</template>
