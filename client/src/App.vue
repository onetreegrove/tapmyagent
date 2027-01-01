<script setup lang="ts">
import {
  ref,
  computed,
  onMounted,
  onBeforeUnmount,
  nextTick,
  shallowRef,
  reactive,
  shallowReactive,
  watch,
} from "vue";
import { Channel, invoke, isTauri } from "@tauri-apps/api/core";
import {
  AtSign,
  CirclePlus,
  Wrench,
  GitFork,
  FileDiff,
  Cpu,
  ChevronDown,
  ListChecks,
  ListPlus,
  Menu,
  RefreshCw,
  Monitor,
  ChevronRight,
  BookOpen,
  Plug,
  X,
  Terminal,
  LockKeyhole,
  ShieldCheck,
  ArrowDown,
  ArrowUp,
  Send,
  TriangleAlert,
} from "lucide-vue-next";
import { engines, examples, type Thread, type Engine } from "./demo";
import {
  decode,
  locateTurn,
  distinct,
  prepend,
  catchUp,
  reconcile,
  update,
  type Page,
  type Turn,
  ChatPreviews,
  type Timeline,
} from "./timeline";
import SearchThreads from "./SearchThreads.vue";
import ThreadBrowser from "./ThreadBrowser.vue";
import ThreadActions from "./ThreadActions.vue";
import {
  directory,
  title,
  project,
  changedRows,
  withFocus,
  type Change,
  type Hit,
} from "./directory";
import ForkThread from "./ForkThread.vue";
import { forkPoints } from "./fork";
import NewThread from "./NewThread.vue";
import Runtime from "./Runtime.vue";
import Changes from "./Changes.vue";
import { useReferences } from "./useReferences";
import PermissionPicker from "./PermissionPicker.vue";
import {
  label as permissionLabel,
  effectiveLabel,
  type Permission,
  type Choice,
  type Effective,
} from "./permissions";
import ModelPicker from "./ModelPicker.vue";
import PromptForm from "./PromptForm.vue";
import RemoteFile from "./RemoteFile.vue";
import type { PreviewTarget } from "./remote";
import HistoryList from "./HistoryList.vue";
import MessageBody from "./MessageBody.vue";
import UpdatePanel from "./UpdatePanel.vue";
import ProxyPanel from "./ProxyPanel.vue";
import type { Route } from "./proxy";
import { useMobile } from "./useMobile";
import { useReader } from "./useReader";
import { localReading, type Reading } from "./readingSessions";
import { foregroundReads, wakeSignals } from "./foreground";
import { useRecovery } from "./useRecovery";
import { useCodexFocus } from "./useCodexFocus";
import { key, type NewProject, type Pending } from "./useTurn";
import { useTracks } from "./useTracks";
import { useTasks, attention, type Task } from "./useTasks";
import { sourceName } from "./project";
import InputTools from "./InputTools.vue";
import { commands, labels, intent, insertPhrase, type Tool } from "./tools";
import Attachments from "./Attachments.vue";
import PluginPanel from "./PluginPanel.vue";
import AccountPanel from "./AccountPanel.vue";
import AlertSettings from "./AlertSettings.vue";
import LocalSettings from "./LocalSettings.vue";
import { useLocal } from "./local";
import QueuePanel from "./QueuePanel.vue";
import { queueKey, type QueueMemory } from "./queue";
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
const {
  main,
  historyList,
  nearEnd,
  timeline,
  screen,
  sessions,
  restored,
  restore,
  bookmark,
  chat,
  unread,
  show: display,
  jump,
  scrolled,
  reset,
} = useReader();
const operator = ref(false);
const fileDialog = ref<HTMLDialogElement>();
const downloading = ref(false);
const filePreview = shallowRef<PreviewTarget>();
const toolDialog = ref<HTMLDialogElement>(),
  toolPending = ref(false),
  memory = ref<string[]>([]);
const runtimeOpen = ref(false);
const diffDialog = ref<HTMLDialogElement>();
const viewingChanges = ref(false);
const permissionDialog = ref<HTMLDialogElement>();
const permissionTarget = shallowRef<{
  profile: string;
  thread?: string;
  name: string;
}>();
const newPermission = ref<Permission>();
const modelDialog = ref<HTMLDialogElement>();
const pickingModel = ref(false);
const searchDialog = ref<HTMLDialogElement>();
const searching = ref(false),
  searchError = ref("");
const actionsDialog = ref<HTMLDialogElement>();
const actionTarget = shallowRef<Thread>();
const changing = ref(false),
  changeError = ref("");
const archived = ref(false),
  directoryRevision = ref(0);
const forkDialog = ref<HTMLDialogElement>();
const forkTarget = shallowRef<{
  source: Thread;
  profile: string;
  initial?: string;
}>();
const forking = ref(false);
const origins = shallowReactive(
  new Map<
    string,
    { parent: string; source?: string; position?: string } | null
  >(),
);
const newDialog = ref<HTMLDialogElement>();
const newOpen = ref(false);
const creating = ref(false);
const queueDialog = ref<HTMLDialogElement>();
const queueOpen = ref(false),
  queueWriting = ref(false);
const queues = reactive(new Map<string, QueueMemory>());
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
  local.revoke();
  alertTarget.value = undefined;
  if (android && saved.value)
    void invoke("alert_settings", {
      profile: profile.value,
      enabled: false,
    }).catch(() => {});
  if (message) error.value = message;
  clearTurn();
  clear();
  list.value = [];
  drawer.value = false;
  dismissDialog.value?.close();
  queueDialog.value?.close();
  queues.clear();
  taskDialog.value?.close();
  actionsDialog.value?.close();
  searchDialog.value?.close();
  forkDialog.value?.close();
  permissionDialog.value?.close();
  newDialog.value?.close();
  creating.value = false;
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
  activity,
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
const local = useLocal(primary, queues);
const previews = new ChatPreviews();
const opening = shallowRef<Thread>();
function readingId(id: string, t: Thread) {
  return JSON.stringify([profile.value, id, t.id]);
}
function cachedReading(id: string, t: Thread): Reading | undefined {
  const memory = sessions.get(readingId(id, t));
  if (memory) return memory;
  const copy = local.copies.value.find(c => c.engine === id && c.thread === t.id);
  if (copy?.messages.length) return localReading(copy.messages);
}
const preview = computed(() => {
  const thread = opening.value?.id;
  if (!thread) return [];
  return previews.get(key({ engine: engine.value, thread }));
});
const localWarning = computed(
  () => local.problems.value.drafts || local.problems.value.reading,
);
function show(next: Timeline, mode: Parameters<typeof display>[1]) {
  if (mode === "refresh") {
    next = reconcile(screen.value, next);
    if (next === timeline.value) return Promise.resolve();
  }
  if (
    selected.value &&
    live.value &&
    !revoked.value &&
    (mode === "first" || mode === "refresh")
  ) {
    previews.remember(key({ engine: engine.value, thread: selected.value.id }), next);
    local.remember(
      engine.value,
      selected.value.id,
      title(selected.value),
      next,
    );
  }
  const id = selected.value && live.value && !revoked.value
    ? readingId(engine.value, selected.value) : "";
  return display(next, mode, id);
}
const toolsOpen = ref(false);
const extrasOpen = ref(false);
const preparing = ref(false);
const updateDialog = ref<HTMLDialogElement>(),
  updateOpen = ref(false),
  updateLock = ref(false);
const proxyDialog = ref<HTMLDialogElement>(),
  proxyOpen = ref(false),
  proxyLock = ref(false),
  proxyChanged = ref(false),
  pairProxy = ref<Route>();
function showProxies() {
  proxyOpen.value = true;
  proxyDialog.value?.showModal();
}
function closeProxies() {
  proxyOpen.value = false;
  if (proxyChanged.value && live.value && !revoked.value && !adding.value)
    void run(refresh);
  proxyChanged.value = false;
}
const { busy, error, delay, retryable, run, retry, sync, resume } = useRecovery(
  () =>
    !!live.value &&
    !revoked.value &&
    !running.value &&
    !newOpen.value &&
    !updateOpen.value &&
    !proxyOpen.value &&
    !toolsOpen.value &&
    !extrasOpen.value &&
    !preparing.value &&
    !queueOpen.value &&
    !permissionTarget.value &&
    !forkTarget.value &&
    !actionTarget.value &&
    !searching.value,
  refresh,
  revoke,
  () => !!selected.value && current.value?.status === "online",
  syncChat,
);
// Cache validation has its own lifetime. Opening a drawer, typing a draft or
// another running task must not cancel the only request for this conversation.
const readingSync = foregroundReads(
  () => !!restored.value && !!live.value && !revoked.value && !document.hidden,
  async (currentRead) => {
    const visit = restored.value, thread = selected.value, id = engine.value;
    if (!visit || !thread) return;
    const valid = () => currentRead() && restored.value === visit &&
      id === engine.value && thread.id === selected.value?.id;
    const latest = await history(id, thread);
    if (!valid()) return;
    const fresh = visit.local ? latest : await catchUp(visit.page, latest, (cursor) =>
      valid() ? history(id, thread, cursor) : Promise.resolve({ rows: [] }),
    );
    if (valid()) await show(fresh, "refresh");
  },
  revoke,
);
watch(restored, (visit) => {
  sync.cancel();
  readingSync.cancel();
  if (visit) readingSync.schedule(0);
}, { flush: "sync" });
onBeforeUnmount(readingSync.cancel);
const signals = wakeSignals(
  () => (live.value && !revoked.value ? profile.value : ""),
  () => document.hidden,
  () => {
    void invoke("wake_tracks", { profile: profile.value }).catch(() => {});
    if (restored.value) readingSync.schedule(0);
    else resume();
    if (!busy.value) void primary.resumeInterrupted();
  },
  () => {
    resume();
    readingSync.cancel();
    void local.flush();
  },
);
onMounted(() => {
  document.addEventListener("visibilitychange", signals.visibility);
  window.addEventListener("online", signals.online);
  if (android) {
    const events = new Channel<string>();
    events.onmessage = signals.network;
    void invoke("watch_network", { events }).catch(() => {});
  }
});
onBeforeUnmount(() => {
  document.removeEventListener("visibilitychange", signals.visibility);
  window.removeEventListener("online", signals.online);
  void local.flush();
});
const syncWarning = computed(() => restored.value ? readingSync.warning.value : sync.warning.value);
function retrySync() {
  if (restored.value) readingSync.schedule(0);
  else sync.schedule(0);
}
const modal = ref<HTMLDialogElement>(),
  address = ref("wss://"),
  code = ref(""),
  pem = ref(""),
  device = ref("");
const list = ref<Engine[]>(engines),
  engine = ref("codex"),
  rows = shallowRef<Thread[]>([]),
  selected = ref<Thread>();

// An automatic read never owns the screen. User navigation, writes, and
// pairing changes supersede it even when they finish before the read does.
watch(
  [profile, engine, selected, revoked, running, changing, creating, forking, proxyChanged],
  sync.cancel,
  { flush: "sync" },
);

const pluginOpen = ref(false);
const accountDialog = ref<HTMLDialogElement>(),
  accountOpen = ref(false),
  accountLock = ref(false);
function feature(id: string, cap: string) {
  return (
    operator.value &&
    !revoked.value &&
    list.value.some(
      (e) =>
        e.id === id &&
        e.protocol === "agent-v1" &&
        (e.status === "online" || (id === "agy" && e.status === "history")) &&
        e.capabilities.includes(cap),
    )
  );
}
watch([profile, revoked], () => {
  accountDialog.value?.close();
  proxyDialog.value?.close();
  pairProxy.value = undefined;
});
useMobile(
  android,
  drawer,
  [
    updateDialog,
    proxyDialog,
    accountDialog,
    modal,
    dismissDialog,
    promptDialog,
    interruptDialog,
    agyDialog,
    queueDialog,
    taskDialog,
    forkDialog,
    permissionDialog,
    newDialog,
    actionsDialog,
    searchDialog,
    modelDialog,
    fileDialog,
    toolDialog,
    diffDialog,
  ],
  computed(
    () =>
      busy.value ||
      creating.value ||
      changing.value ||
      forking.value ||
      updateLock.value ||
      proxyLock.value ||
      accountLock.value ||
      toolPending.value ||
      queueWriting.value,
  ),
);
const current = computed(() => list.value.find((e) => e.id === engine.value));
const canCreate = computed(() => {
  const e = current.value;
  return (
    !!live.value &&
    operator.value &&
    !revoked.value &&
    e?.id === "codex" &&
    e.status === "online" &&
    e.protocol === "agent-v1" &&
    ["thread.create", "runtime.full"].every((c) => e.capabilities.includes(c))
  );
});
const canFork = computed(
  () => !restored.value && canCreate.value && !!selected.value && !selected.value.archived,
);
const points = computed(() =>
  canFork.value
    ? forkPoints(
        timeline.value,
        visible.value ? operation.value?.turnId : undefined,
      )
    : [],
);
const forkButtons = computed(
  () =>
    new Map(
      points.value.flatMap((p) =>
        p.message ? [[p.message, p.id] as const] : [],
      ),
    ),
);
const forkLatest = computed(
  () =>
    !visible.value &&
    selected.value?.status?.type !== "active" &&
    !!points.value.length &&
    points.value[0].id === timeline.value.rows.at(-1)?.id,
);
// Resolve only the thread opened by the user. This optional metadata read
// must never delay the transcript or guess a parent from duplicate titles.
watch(
  [profile, engine, () => selected.value?.id, canCreate],
  async ([owner, id, thread, permitted], _, onCleanup) => {
    if (!permitted || id !== "codex" || !thread || origins.has(thread)) return;
    let stale = false;
    onCleanup(() => {
      stale = true;
    });
    try {
      const parent =
        selected.value?.forkedFromId ??
        (await invoke<string | null>("fork_source", {
          profile: owner,
          thread,
        }));
      if (!stale && !origins.has(thread))
        origins.set(thread, parent ? { parent } : null);
    } catch {
      /* A future selection can retry the optional metadata read. */
    }
  },
);
const origin = computed(() => {
  const thread = selected.value;
  if (engine.value !== "codex" || !thread) return;
  const record = origins.get(thread.id);
  const parent = thread.forkedFromId || record?.parent;
  if (!parent) return;
  const source = rows.value.find((t) => t.id === parent);
  return {
    source: source ? title(source) : record?.source || parent,
    position: record?.position,
  };
});
async function forkFromList() {
  const t = actionTarget.value;
  if (!t || t.archived || !canCreate.value || changing.value || busy.value)
    return;
  actionsDialog.value?.close();
  if ((await run(() => read(t))) && selected.value?.id === t.id) openFork();
}
function openFork(initial?: string) {
  const source = selected.value;
  if (!canFork.value || !source || forkTarget.value || busy.value) return;
  void run(async () => {
    forkTarget.value = { source, profile: profile.value, initial };
    await nextTick();
    forkDialog.value?.showModal();
  });
}
async function openBranch(thread: Thread, history: Timeline, position: string) {
  const target = forkTarget.value;
  if (
    !target ||
    revoked.value ||
    profile.value !== target.profile ||
    engine.value !== "codex" ||
    target.source.id !== selected.value?.id
  )
    return;
  origins.set(thread.id, {
    parent: target.source.id,
    source: title(target.source),
    position,
  });
  rows.value = distinct([thread, ...rows.value]);
  selected.value = thread;
  archived.value = false;
  query.value = "";
  directoryRevision.value++;
  drawer.value = false;
  forkDialog.value?.close();
  reset();
  await show(history, "first");
}
const canManage = computed(
  () =>
    !!live.value &&
    operator.value &&
    !revoked.value &&
    current.value?.id === "codex" &&
    current.value.status === "online" &&
    current.value.capabilities.includes("runtime.full"),
);
const queueId = computed(() =>
  canManage.value && selected.value && !selected.value.archived
    ? queueKey(profile.value, selected.value.id)
    : "",
);
const queueMemory = computed(() => queues.get(queueId.value));
watch(queueId, () => queueDialog.value?.close());
async function showQueue(fromList = false) {
  if (busy.value || queueWriting.value || queueOpen.value) return;
  if (fromList) {
    const t = actionTarget.value;
    if (!t || t.archived || changing.value) return;
    actionsDialog.value?.close();
    if (!(await run(() => read(t))) || selected.value?.id !== t.id) return;
  }
  if (!queueId.value) return;
  if (!queues.has(queueId.value)) queues.set(queueId.value, { count: 0 });
  queueOpen.value = true;
  await nextTick();
  if (queueId.value) queueDialog.value?.showModal();
}
const canArchive = computed(
  () =>
    canManage.value ||
    !!current.value?.capabilities.includes("thread.archives"),
);
const changeBlocked = computed(() => {
  const t = actionTarget.value;
  return (
    !t ||
    !canManage.value ||
    t.status?.type === "active" ||
    tracking.value.some(({ op }) => op.engine === "codex" && op.thread === t.id)
  );
});
function manageThread(t: Thread) {
  if (!canManage.value || changing.value || busy.value) return;
  void run(async () => {
    actionTarget.value = t;
    changeError.value = "";
    await nextTick();
    actionsDialog.value?.showModal();
  });
}
async function applyChange(change: Change) {
  const t = actionTarget.value;
  const owner = profile.value;
  if (!t || changeBlocked.value || changing.value || busy.value) return;
  changing.value = true;
  changeError.value = "";
  try {
    // Keep writes outside useRecovery: even a lost acknowledgement is
    // reconciled only with a read of this exact thread in Rust.
    await invoke("change_thread", { profile: owner, thread: t.id, change });
    if (owner !== profile.value || revoked.value || engine.value !== "codex")
      return;
    rows.value = changedRows(rows.value, t, change);
    if (selected.value?.id === t.id) {
      selected.value =
        change.kind === "rename"
          ? { ...selected.value, name: change.name }
          : { ...selected.value, archived: change.kind === "archive" };
    }
    if (change.kind === "restore") {
      archived.value = false;
      query.value = "";
    }
    directoryRevision.value++;
    actionsDialog.value?.close();
    void refreshTasks();
  } catch (e) {
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked") revoke(failure.message);
    else changeError.value = failure?.message || String(e);
  } finally {
    changing.value = false;
  }
}
function openNew() {
  if (!canCreate.value || busy.value || primary.operation.value) return;
  // Cancel any scheduled read retry before opening. Writes never run under
  // the read-retry policy.
  void run(async () => {
    newPermission.value = primary.permissions.initial.value;
    newOpen.value = true;
    await nextTick();
    newDialog.value?.showModal();
  });
}
async function startNew(project: NewProject, message: string) {
  if (!canCreate.value || !newOpen.value) throw Error("请刷新网关后再试");
  await primary.createThread(
    newPermission.value
      ? { ...project, permission: newPermission.value }
      : project,
    message,
    (id) => {
      const thread: Thread = {
        ...project,
        id,
        preview: message.slice(0, 100),
        status: { type: "idle" },
      };
      query.value = "";
      archived.value = false;
      directoryRevision.value++;
      rows.value = distinct([thread, ...rows.value]);
      reset();
      selected.value = thread;
      drawer.value = false;
      creating.value = false;
      newDialog.value?.close();
    },
  );
}
const { tasks, opened, loading, issues, refreshTasks, known } = useTasks(
  () => (live.value && !revoked.value ? profile.value : ""),
  list,
  tracking,
  revoke,
  () => busy.value,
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
    selected.value.archived ||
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
    !restored.value &&
    !activeTurn.value &&
    (engine.value === "agy"
      ? !!timeline.value.inputRevision && !timeline.value.historyPartial
      : selected.value?.canAcceptDirectInput !== false &&
        !["active", "systemError"].includes(
          selected.value?.status?.type ?? "",
        )),
);
useCodexFocus(
  profile,
  () =>
    engine.value === "codex" &&
    writable.value &&
    !revoked.value &&
    !proxyChanged.value &&
    !timeline.value.historyPartial
      ? selected.value?.id
      : undefined,
  () => sync.schedule(100),
  revoke,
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
const {
  selected: permissionChoice,
  current: effectivePermission,
  initial: defaultPermission,
} = primary.permissions;
const permissionText = computed(() =>
  permissionChoice.value
    ? "下轮 · " + permissionLabel(permissionChoice.value.value)
    : effectivePermission.value
      ? "上次确认 · " + effectiveLabel(effectivePermission.value)
      : "权限",
);
const highAccess = computed(
  () =>
    permissionChoice.value?.value.mode === "full" ||
    effectivePermission.value?.sandbox === "dangerFullAccess",
);
function choosePermissions(creating = false) {
  if (
    busy.value ||
    permissionTarget.value ||
    (creating ? !newOpen.value : !modelTarget.value || !canManage.value)
  )
    return;
  void run(async () => {
    permissionTarget.value = {
      profile: profile.value,
      thread: creating ? undefined : selected.value?.id,
      name: creating ? "新建会话" : title(selected.value!),
    };
    await nextTick();
    if (permissionTarget.value) permissionDialog.value?.showModal();
  });
}
function reportPermission(value: Effective | null) {
  const t = permissionTarget.value;
  if (
    t?.thread &&
    t.profile === profile.value &&
    t.thread === selected.value?.id &&
    engine.value === "codex"
  )
    primary.permissions.report(
      { profile: t.profile, thread: t.thread, engine: "codex" },
      value,
    );
}
function applyPermission(choice: Choice) {
  const t = permissionTarget.value;
  if (
    !t ||
    t.profile !== profile.value ||
    engine.value !== "codex" ||
    (t.thread
      ? t.thread !== selected.value?.id || !modelTarget.value
      : !newOpen.value)
  )
    return;
  primary.permissions.apply(choice, !t.thread);
  if (!t.thread) newPermission.value = choice.permission;
  permissionDialog.value?.close();
}
watch([profile, modelTarget], () => {
  if (permissionTarget.value?.thread) permissionDialog.value?.close();
});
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
  sources: referenceSources,
  source: referenceSource,
  switchSource,
  failed: searchFailed,
  retry: retrySearch,
  paths,
  resources,
  select: selectResource,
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
      !current.value?.capabilities.some((c) =>
        [
          "input.paths",
          "input.files",
          "input.apps",
          "input.plugins",
          "input.skills",
          "input.slashSkills",
        ].includes(c),
      )
    )
      return;
    return {
      profile: profile.value,
      engine: engine.value,
      thread: selected.value.id,
      capabilities: current.value.capabilities,
    };
  },
  draft,
  primary.refs,
  revoke,
);
const openFile = computed(() => {
  const owner = profile.value,
    id = engine.value,
    thread = selected.value?.id;
  if (
    !thread ||
    !live.value ||
    revoked.value ||
    !operator.value ||
    selected.value?.archived ||
    current.value?.status !== "online" ||
    !current.value.capabilities.includes(
      id === "codex" ? "activity.file" : "desktop.files",
    )
  )
    return;
  return (path: string) => {
    filePreview.value = { profile: owner, engine: id, thread, path };
    fileDialog.value?.showModal();
  };
});
watch(openFile, (open) => {
  // Returning from the Android picker refreshes the catalog, which can
  // replace the callback even though this file is still in the same chat.
  const target = filePreview.value;
  if (
    open &&
    target?.profile === profile.value &&
    target.engine === engine.value &&
    target.thread === selected.value?.id
  )
    return;
  fileDialog.value?.close();
  filePreview.value = undefined;
});
// Text deltas don't change which history rows the live reply replaces.
const hasReplies = computed(() => replies.value.length > 0);
const injectedTurns = computed<Set<string | undefined>>((previous) => {
  const next = new Set(replies.value.filter((p) => p.user).map((p) => p.turn));
  return previous &&
    previous.size === next.size &&
    [...next].every((id) => previous.has(id))
    ? previous
    : next;
});
const rendered = computed(() => {
  const op = operation.value;
  if (!op || !visible.value) return chat.value;
  // Reopening a running AGY conversation can also load injected steps
  // in the history page. Render each of those only once, in stream order.
  const injected = injectedTurns.value;
  const rows = injected.size
    ? screen.value.rows.filter((r) => !injected.has(r.id))
    : screen.value.rows;
  if (op.observing)
    return rows.flatMap((r) =>
      r.id === op.turnId && hasReplies.value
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
const files = primary.files;
const refs = primary.refs;
const canAttach = computed(() => !!modelTarget.value && canManage.value && canChoose.value);
watch([profile, modelTarget], () => {
  preparing.value = false;
  extrasOpen.value = false;
}, { flush: "sync" });
function toggleExtras() {
  closePaths();
  if (!canAttach.value) return tools();
  extrasOpen.value = !extrasOpen.value;
  if (extrasOpen.value) editor.value?.blur();
}
function reference() {
  extrasOpen.value = false;
  startPath();
}
const referenceLabels = { files: "文件", ...sourceName, slash: "命令" };

const commandOptions = computed(() =>
  canManage.value && selected.value?.cwd
    ? commands.filter((k) =>
        current.value?.capabilities.includes("thread." + k),
      )
    : [],
);
const slashOptions = computed(() => {
  const token =
    editor.value && modelTarget.value ? draft.value.match(/^\/(\w*)$/) : null;
  return token
    ? commandOptions.value.filter(
        (k) => k !== "shell" && k.startsWith(token[1]),
      )
    : [];
});
const toolStart = shallowRef<{
  kind?: Tool;
  input: string;
  source?: string;
  start: number;
  end: number;
  latest?: string;
}>();
let reloadAfter = false;
function tools(kind?: Tool, source?: string) {
  if (!modelTarget.value || busy.value || error.value || toolsOpen.value)
    return;
  const start = editor.value?.selectionStart ?? draft.value.length;
  toolStart.value = {
    kind,
    source,
    input: source ? (intent(source)?.input ?? "") : "",
    start,
    end: editor.value?.selectionEnd ?? start,
    latest: timeline.value.rows.at(-1)?.id,
  };
  closePaths();
  extrasOpen.value = false;
  toolsOpen.value = true;
  toolDialog.value?.showModal();
}
function applied() {
  if (toolStart.value?.source === draft.value) draft.value = "";
  reloadAfter = true;
}
function closeTools() {
  toolsOpen.value = false;
  toolStart.value = undefined;
  if (reloadAfter && !revoked.value) void run(refresh);
  reloadAfter = false;
}
watch([profile, modelTarget], () => {
  reloadAfter = false;
  toolDialog.value?.close();
});
watch(profile, () => (memory.value = []));
async function insertTool(value: string) {
  const pos = toolStart.value;
  if (!pos || !modelTarget.value) return;
  const result = insertPhrase(draft.value, pos.start, pos.end, value);
  draft.value = result.text;
  toolDialog.value?.close();
  await nextTick();
  editor.value?.focus();
  editor.value?.setSelectionRange(result.caret, result.caret);
  locate();
}
function submit() {
  if (
    preparing.value ||
    busy.value ||
    error.value ||
    !writable.value ||
    operation.value
  )
    return;
  const action = engine.value === "codex" ? intent(draft.value) : undefined;
  if (action) tools(action.kind, draft.value);
  else void send();
}
const available = (e: Engine) =>
  e.protocol === "agent-v1" &&
  ["online", "history"].includes(e.status) &&
  ["thread.list", "activity.groups", "activity.snapshots"].every((c) =>
    e.capabilities?.includes(c),
  );
const searchable = computed(() =>
  list.value.filter(
    (e) =>
      ["codex", "agy"].includes(e.id) &&
      available(e) &&
      e.capabilities.includes("activity.search") &&
      (!archived.value ||
        e.capabilities.includes("runtime.full") ||
        e.capabilities.includes("thread.archives")),
  ),
);
function openSearch() {
  void run(async () => {
    searchError.value = "";
    searching.value = true;
    await nextTick();
    searchDialog.value?.showModal();
  });
}
async function openHit(hit: Hit) {
  if (busy.value || !searching.value) return;
  const owner = profile.value;
  const scope = archived.value;
  const valid = () =>
    owner === profile.value &&
    !revoked.value &&
    searching.value &&
    searchDialog.value?.open;
  searchError.value = "";
  await run(async () => {
    try {
      const snapshot = await directory(owner, hit.engine, scope);
      if (!valid()) return;
      const t = snapshot.data.find((t) => t.id === hit.id);
      if (!t) throw Error("会话已不在当前列表，请重新搜索");
      let latest = await history(hit.engine, t);
      let messageKey: string | undefined;
      if (hit.turnId) {
        const located = await locateTurn(
          latest,
          hit.turnId,
          hit.itemId,
          async (cursor) => {
            if (!valid()) throw Error("搜索已关闭");
            return history(hit.engine, t, cursor);
          },
        );
        latest = located.page;
        messageKey = located.key;
      }
      if (!valid()) return;
      // Archived results must not replace the non-archived recent list.
      const recent =
        scope && engine.value !== hit.engine
          ? await page(hit.engine)
          : undefined;
      if (!valid()) return;
      if (!scope || recent) {
        rows.value = recent?.data ?? snapshot.data;
        more.value = recent?.nextCursor ?? undefined;
      }
      engine.value = hit.engine;
      query.value = "";
      selected.value = t;
      reset();
      await show(latest, "first");
      if (!valid()) return;
      if (messageKey && historyList.value?.reveal(messageKey)) {
        await nextTick();
        if (!valid()) return;
      }
      searchDialog.value?.close();
      drawer.value = false;
      if (messageKey) {
        const node = Array.from(
          main.value?.querySelectorAll<HTMLElement>("article[data-message]") ??
            [],
        ).find((n) => n.dataset.message === messageKey);
        node?.scrollIntoView({ block: "center" });
        node?.animate(
          [{ backgroundColor: "#fcebc0" }, { backgroundColor: "transparent" }],
          { duration: 2200 },
        );
      }
    } catch (e) {
      if (!valid()) return;
      const failure = e as { kind?: string; message?: string };
      if (failure?.kind === "revoked") revoke(failure.message);
      else searchError.value = failure?.message || String(e);
    }
  });
}
function clear() {
  opening.value = undefined;
  previews.clear();
  sessions.clear();
  origins.clear();
  archived.value = false;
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
  const owner = profile.value,
    id = engine.value,
    thread = selected.value,
    cursor = timeline.value.cursor;
  const earlier = await history(id, thread, cursor);
  if (
    revoked.value ||
    owner !== profile.value ||
    id !== engine.value ||
    thread.id !== selected.value?.id ||
    cursor !== timeline.value.cursor
  )
    return;
  await show(prepend(timeline.value, earlier), "older");
}
function navigateAgent(t: Thread) {
  if (busy.value || !canInspect.value || !runtimeOpen.value) return;
  const owner = profile.value,
    id = engine.value,
    from = selected.value?.id;
  diffDialog.value?.close();
  void run(async () => {
    if (
      owner === profile.value &&
      engine.value === id &&
      selected.value?.id === from
    )
      await read(t);
  });
}
// Returning to the list cancels a slow open immediately. The underlying
// request is a read only and its eventual result has no route back to the UI.
let cancelOpen: (() => void) | undefined;
watch(drawer, (open) => {
  if (open) cancelOpen?.();
}, { flush: "sync" });
async function openHistory(id: string, thread: Thread) {
  bookmark();
  opening.value = thread;
  drawer.value = false;
  const cancelled = new Promise<undefined>((resolve) => {
    cancelOpen = () => resolve(undefined);
  });
  try {
    return await Promise.race([history(id, thread), cancelled]);
  } finally {
    cancelOpen = undefined;
    opening.value = undefined;
  }
}
async function read(t: Thread, fromList = false) {
  if (
    t.id === selected.value?.id &&
    !!t.archived === !!selected.value.archived
  ) {
    drawer.value = false;
    return;
  }
  const owner = profile.value, id = engine.value;
  const cached = fromList && live.value && cachedReading(id, t);
  if (cached) {
    if (!t.archived) rows.value = withFocus(rows.value, t);
    selected.value = t;
    drawer.value = false;
    await restore(readingId(id, t), cached);
    return;
  }
  const wasOpen = drawer.value;
  let next: Timeline | undefined;
  try {
    next = fromList && live.value ? await openHistory(id, t) : await history(id, t);
  } catch (error) {
    if (fromList && wasOpen) drawer.value = true;
    throw error;
  }
  if (!next) return;
  if (revoked.value || profile.value !== owner || engine.value !== id) return;
  reset();
  if (!t.archived) rows.value = withFocus(rows.value, t);
  selected.value = t;
  drawer.value = false;
  await show(next, live.value ? "first" : "demo");
}
async function load(id: string, keep = false, catalog = list.value) {
  const same = keep && id === engine.value;
  // Overlap the selected chat and its summary list. Never publish a stale
  // result if the thread disappeared or the directory chose another one.
  const current = live.value && same ? selected.value : undefined;
  const reading = current
    ? history(id, current).then(
        (value) => ({ value }),
        (error: unknown) => ({ error }),
      )
    : undefined;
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
  let cursor = retaining ? more.value : result.nextCursor || undefined;
  let combined = retaining ? distinct([...next, ...rows.value]) : next;
  let retained = same
    ? next.find((t) => t.id === selected.value?.id)
    : undefined;
  // The current or pending thread may be beyond the first summary page.
  const focus =
    selected.value?.id ||
    (id === operation.value?.engine ? operation.value?.thread : undefined);
  if (
    live.value &&
    same &&
    focus &&
    !retained &&
    (result.nextCursor || selected.value?.archived)
  ) {
    const archiveScope = !!selected.value?.archived;
    const snapshot = await directory(profile.value, id, archiveScope);
    if (revoked.value) return;
    retained = snapshot.data.find((t) => t.id === focus);
    if (!archiveScope) {
      combined = snapshot.data;
      cursor = undefined;
    }
  }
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
    more.value = cursor;
  }
  const cached = first && live.value && !selected.value && cachedReading(id, first);
  let fresh: Timeline = { rows: [] };
  if (first && reading && first.id === current?.id) {
    const result = await reading;
    if ("error" in result) throw result.error;
    fresh = result.value;
  } else if (first && !cached) {
    const result = !selected.value && live.value
      ? await openHistory(id, first)
      : await history(id, first);
    if (!result) return;
    fresh = result;
  }
  if (retained && live.value) {
    fresh = await catchUp(timeline.value, fresh, (cursor) =>
      history(id, retained, cursor),
    );
  }
  if (revoked.value) return;
  if (!same) {
    query.value = "";
    archived.value = false;
  }
  directoryRevision.value++;
  list.value = catalog;
  engine.value = id;
  rows.value = combined;
  summariesAt = Date.now();
  more.value = cursor;
  selected.value = first;
  if (!keep) drawer.value = false;
  if (first && cached) {
    drawer.value = false;
    await restore(readingId(id, first), cached);
    return;
  }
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
    archived.value = false;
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

// Revalidate the visible conversation without entering the global busy
// state. Never pick the first thread or walk the directory on foreground.
async function syncChat(currentRead: () => boolean) {
  if (restored.value) return;
  const thread = selected.value;
  if (!thread) return;
  const id = engine.value, previous = timeline.value;
  const valid = () => currentRead() && previous === timeline.value;
  const latest = await history(id, thread);
  if (!valid()) return;
  const fresh = await catchUp(previous, latest, async (cursor) => {
    if (!valid()) return { rows: [] };
    return history(id, thread, cursor);
  });
  if (!valid()) return;
  await show(fresh, "refresh");
  if (!currentRead()) return;
  const status = thread.status?.type;
  if (
    drawer.value || status === "active" || status === "systemError" ||
    thread.canAcceptDirectInput === false
  ) await refreshSummaries();
}

// A hidden drawer need not block chat. Fetch just the first page when the
// user opens it, retaining previously paged rows if there is more history.
let summariesAt = 0;
let listing: symbol | undefined;
async function refreshSummaries() {
  if (
    listing || busy.value || !live.value || !selected.value || revoked.value ||
    changing.value || running.value
  ) return;
  const token = Symbol();
  listing = token;
  const owner = profile.value, id = engine.value, before = rows.value;
  const thread = selected.value;
  try {
    const result = await page(id);
    if (
      token !== listing || revoked.value || before !== rows.value ||
      thread !== selected.value || owner !== profile.value || id !== engine.value
    ) return;
    summariesAt = Date.now();
    const keep = !!result.nextCursor && before.length > 0;
    const data = distinct(keep ? [...result.data, ...before] : result.data);
    rows.value = thread.archived ? data : withFocus(data, thread);
    if (!keep) more.value = result.nextCursor || undefined;
    const updated = result.data.find((t) => t.id === thread.id);
    if (!thread.archived && updated && !updated.archived &&
        (drawer.value || updated.status?.type !== thread.status?.type ||
          updated.canAcceptDirectInput !== thread.canAcceptDirectInput))
      selected.value = updated;
  } catch (e) {
    // A stale drawer is not a reason to block or discard an open chat.
    const failure = e as {kind?: string; message?: string};
    if (owner === profile.value && failure?.kind === "revoked")
      revoke(failure.message ?? "授权已失效");
  } finally {
    if (token === listing) listing = undefined;
  }
}
watch([profile, engine, busy, running, changing], () => {
  listing = undefined;
}, { flush: "sync" });
watch(drawer, (open) => {
  if (open && Date.now() - summariesAt > 15000) void refreshSummaries();
});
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
async function activate(info: SessionInfo | null, keepDrafts = true) {
  local.reset();
  if (!keepDrafts)
    for (const k of queues.keys())
      if (JSON.parse(k)[0] === profile.value) queues.delete(k);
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
  if (android && saved.value) await local.load(profile.value);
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
    await local.flush();
    const info = await invoke<SessionInfo>("pair", {
      progress,
      request: {
        profile: profile.value || null,
        remember: remember.value,
        address: address.value.trim(),
        code: code.value.trim(),
        pem: pem.value.trim(),
        proxy: pairProxy.value?.id ?? null,
      },
    });
    await activate(info);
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
      await local.flush();
      await activate(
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
    await local.flush();
    const info = await invoke<SessionInfo | null>("disconnect", {
      profile: profile.value || null,
    });
    await activate(info, false);
    remember.value = false;
  });
  if (removed) await run(reloadGateway);
}
type AlertTarget = {
  profile: string;
  engine: "agy" | "codex";
  thread: string;
  turn: string;
};
const alertTarget = ref<AlertTarget>();
const alertNotice = ref("");
let taking = false;
async function takeAlert() {
  if (!android || document.hidden || taking) return;
  taking = true;
  try {
    const dest = await invoke<AlertTarget | null>("take_alert");
    if (dest) {
      alertTarget.value = dest;
      alertNotice.value = "";
    }
  } finally {
    taking = false;
  }
}
async function locateAlert(dest: AlertTarget) {
  if (busy.value || document.querySelector("dialog[open]")) return;
  if (dest.profile !== profile.value) {
    alertNotice.value = others.value.some((o) => o.profile === dest.profile)
      ? "此提醒来自另一台网关，请先在管理中切换到 " +
        others.value.find((o) => o.profile === dest.profile)?.address
      : "提醒对应的配对已移除";
    if (!others.value.some((o) => o.profile === dest.profile))
      alertTarget.value = undefined;
    return;
  }
  if (revoked.value || !saved.value) {
    alertTarget.value = undefined;
    return;
  }
  alertNotice.value = "正在核对提醒";
  const ok = await run(async () => {
    const id = dest.engine;
    const thread = await invoke<Thread>("alert_thread", {
      profile: dest.profile,
      engine: id,
      thread: dest.thread,
    });
    const latest = await history(id, thread);
    const first = id !== engine.value ? await page(id) : undefined;
    if (
      revoked.value ||
      profile.value !== dest.profile ||
      dest !== alertTarget.value
    )
      return;
    if (
      thread.id !== dest.thread ||
      !latest.rows.some((row) => row.id === dest.turn)
    )
      throw Error("该轮次已不在最近记录中，请从会话列表核对");
    if (first) more.value = first.nextCursor ?? undefined;
    rows.value = distinct([thread, ...(first?.data ?? rows.value)]);
    engine.value = id;
    selected.value = thread;
    archived.value = drawer.value = false;
    query.value = "";
    reset();
    await show(latest, "first");
    alertNotice.value =
      latest.rows.at(-1)?.id !== dest.turn
        ? "任务已有新轮次，已显示最新记录"
        : "已核对提醒对应的会话";
  });
  if (ok && alertTarget.value === dest) alertTarget.value = undefined;
  if (!ok) alertNotice.value = "无法定位提醒，请检查网关后重试";
}
function checkAlert() {
  const dest = alertTarget.value;
  if (
    dest &&
    !busy.value &&
    !document.hidden &&
    !document.querySelector("dialog[open]")
  )
    void locateAlert(dest);
}
watch(
  [alertTarget, profile, busy],
  ([dest, owner, loading], [before, oldOwner]) => {
    if (!dest || loading) return;
    if (dest !== before || owner !== oldOwner || !alertNotice.value)
      checkAlert();
  },
  { flush: "post" },
);
onMounted(() => {
  window.addEventListener("tap-task", takeAlert);
  document.addEventListener("visibilitychange", takeAlert);
});
onBeforeUnmount(() => {
  window.removeEventListener("tap-task", takeAlert);
  document.removeEventListener("visibilitychange", takeAlert);
});
onMounted(() =>
  run(async () => {
    if (isTauri()) {
      try {
        const info = await invoke<SessionInfo | null>("session_info");
        if (info) await activate(info);
      } catch (e) {
        damaged.value = true;
        modal.value?.showModal();
        throw e;
      }
    }
    await reloadGateway();
  }).finally(takeAlert),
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
      <ThreadBrowser
        :key="profile + ':' + engine"
        v-model:query="query"
        v-model:archived="archived"
        :profile="profile"
        :engine="engine"
        :rows="rows"
        :selected="selected"
        :drawer="drawer"
        :busy="busy"
        :more="!!more"
        :revision="directoryRevision"
        :origins="engine === 'codex' ? origins : undefined"
        :can-create="canCreate"
        :pending="!!primary.operation.value"
        :can-manage="canManage"
        :can-archive="canArchive"
        :can-search="searchable.some((e) => e.id === engine)"
        @advanced="openSearch"
        @open="(t) => run(() => read(t, true))"
        @more="run(threads)"
        @create="openNew"
        @manage="manageThread"
        @revoked="revoke"
      >
        <div v-if="error && drawer" class="error" role="status">
          {{ error
          }}<button v-if="retryable" :disabled="busy" @click="retry">
            重试
          </button>
        </div>
      </ThreadBrowser>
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
    <section v-if="opening" aria-busy="true">
      <header>
        <button class="mobile" aria-label="会话列表" @click="drawer = true">
          <Menu />
        </button>
        <div>
          <strong>{{ title(opening) }}</strong>
          <span role="status">{{ preview.length ? "最近阅读 · 正在同步…" : "正在读取会话…" }}</span>
        </div>
      </header>
      <main>
        <div class="paper">
          <article v-for="(m, index) in preview" :key="index" :class="{ mine: m.user }">{{ m.text }}</article>
        </div>
      </main>
    </section>
    <section v-show="!opening">
      <header>
        <button class="mobile" aria-label="会话列表" @click="drawer = true">
          <Menu />
        </button>
        <div>
          <strong>{{ selected ? title(selected) : "会话浏览" }}</strong>
          <span v-if="restored" role="status">{{ syncWarning ? "最近阅读 · 未同步" : "最近阅读 · 正在同步…" }}</span>
          <span v-else
            >{{
              others.length
                ? live.replace("wss://", "").replace(/\/$/, "") + " · "
                : ""
            }}{{ current?.name }}
            {{ selected ? " / " + project(selected) : "" }}</span
          >
        </div>
        <button
          v-if="canFork"
          class="icon"
          title="创建会话分支"
          aria-label="创建会话分支"
          :disabled="busy"
          @click="openFork()"
        >
          <GitFork />
        </button>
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
      <div v-if="alertTarget || alertNotice" role="status" class="turn-status">
        {{ alertNotice || "有新的任务提醒" }}
        <button v-if="alertTarget" :disabled="busy" @click="checkAlert">
          定位任务
        </button>
        <button
          aria-label="关闭提醒"
          @click="
            alertTarget = undefined;
            alertNotice = '';
          "
        >
          <X />
        </button>
      </div>
      <div v-if="syncWarning && !drawer && !error" class="turn-status" role="status">
        <div>{{ syncWarning }} · 已保留聊天记录</div>
        <button @click="retrySync">重新同步</button>
      </div>
      <div v-if="error && !drawer" class="error" role="status">
        <TriangleAlert />
        <div>
          {{ error }}<small v-if="delay"> · {{ delay }} 秒后重试</small>
        </div>
        <button v-if="retryable" :disabled="busy" @click="retry">
          立即重试
        </button>
      </div>
      <div v-if="origin" class="turn-status branch-origin" role="status">
        <GitFork />
        <div>
          <strong>分支来自 {{ origin.source }}</strong
          ><span v-if="origin.position">{{ origin.position }}</span>
        </div>
      </div>
      <div v-if="selected?.archived" class="turn-status">
        已归档 · 仅供阅读
        <button
          v-if="canManage"
          class="primary"
          :disabled="busy"
          @click="manageThread(selected)"
        >
          恢复会话
        </button>
      </div>
      <div v-if="localWarning && !revoked" class="error" role="status">
        {{ localWarning }} 请打开管理网关。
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
          <HistoryList
            ref="historyList"
            :messages="rendered"
            :name="current?.name"
            :forks="forkButtons"
            :busy="busy"
            :open-file="openFile"
            @fork="openFork"
          />
          <template v-if="visible && operation">
            <article v-if="!operation.observing" class="mine outgoing">
              <div>{{ operation.text }}</div>
              <small v-if="operation.attachmentCount"
                >附件 · {{ operation.attachmentCount }} 个</small
              >
            </article>
            <article
              v-for="part in replies"
              :key="part.id"
              :class="part.user ? 'mine' : 'stream'"
            >
              <b v-if="!part.user"><Terminal />{{ current?.name }}</b
              ><MessageBody :open-file="openFile" :text="part.text" />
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
          <div
            v-if="
              visible && operation.engine === 'codex' && effectivePermission
            "
            class="requested-model"
          >
            当前生效 · {{ effectiveLabel(effectivePermission) }}
          </div>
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
      <button
        class="queue-open"
        v-if="
          queueId &&
          (activeTurn ||
            (visible && operation?.turnId) ||
            queueMemory?.unknown ||
            queueMemory?.count)
        "
        :disabled="busy"
        @click="showQueue()"
      >
        <ListPlus />消息队列{{
          queueMemory?.unknown
            ? " · 结果未知"
            : queueMemory?.count
              ? " · 上次同步 " + queueMemory.count + " 条"
              : ""
        }}
      </button>
      <div
        v-if="modelTarget && canManage && highAccess"
        class="access-warning"
        role="status"
      >
        {{
          effectivePermission?.sandbox === "dangerFullAccess"
            ? "上次确认未启用沙箱"
            : "下轮将完全放行"
        }}
        · 请核对主机权限
      </div>
      <div v-if="slashOptions.length" class="paths">
        <div class="path-options">
          <button
            v-for="k in slashOptions"
            :key="k"
            @mousedown.prevent
            @click="tools(k, draft)"
          >
            {{ labels[k] }}
          </button>
        </div>
      </div>
      <div v-if="hint || paths.length || resources.length" class="paths">
        <div class="path-title">
          <div v-if="referenceSources.length > 1" class="reference-tabs" role="group" aria-label="引用来源">
            <button
              v-for="kind in referenceSources"
              :key="kind"
              :aria-pressed="referenceSource === kind"
              @mousedown.prevent
              @click="switchSource(kind)"
            >{{ referenceLabels[kind] }}</button>
          </div>
          <span v-else>{{ referenceLabels[referenceSource] }}</span>
          <button aria-label="关闭路径建议" @click="closePaths"><X /></button>
        </div>
        <div v-if="hint" class="reference-status" role="status">
          {{ hint }}<button v-if="searchFailed" @click="retrySearch">重试</button>
        </div>
        <div class="path-options" :key="referenceSource">
          <button
            v-for="item in resources"
            :key="item.source + item.path"
            @mousedown.prevent
            @click="selectResource(item)"
          >
            {{ sourceName[item.source] }} · {{ item.name }}
          </button>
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
      <div
        v-if="modelTarget && refs.length"
        class="path-options resource-chips"
      >
        <button
          v-for="item in refs"
          :key="item.path"
          :title="item.path"
          @click="refs = refs.filter((r) => r.path !== item.path)"
        >
          {{ sourceName[item.source] }} · {{ item.name }} <X />
        </button>
      </div>
      <Attachments
        v-if="canAttach"
        :key="profile + modelTarget"
        :android="android"
        :expanded="extrasOpen"
        @collapse="extrasOpen = false"
        @tools="tools()"
        :files="files"
        :disabled="busy || running || !!error"
        @update="files = $event"
        @loading="preparing = $event"
      />
      <form
        v-if="composer && !operation && !activeTurn"
        class="composer"
        @submit.prevent="submit"
      >
        <button
          type="button"
          :aria-label="canAttach ? '添加附件或使用工具' : '输入工具'"
          :aria-expanded="canAttach ? extrasOpen : undefined"
          :disabled="!modelTarget || busy || preparing || !!error"
          @click="toggleExtras"
        >
          <Wrench v-if="!canAttach" />
          <X v-else-if="extrasOpen" />
          <CirclePlus v-else />
        </button>
        <textarea
          v-model="draft"
          ref="editor"
          @focus="extrasOpen = false"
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
          :disabled="!writable && !restored"
          :placeholder="restored ? '可以先写草稿…' : writable ? '继续此会话…' : '会话不可输入，请稍后刷新'"
          @keydown.ctrl.enter.prevent="!$event.isComposing && submit()"
          @keydown.meta.enter.prevent="!$event.isComposing && submit()"
        ></textarea>
        <button
          type="submit"
          class="primary"
          aria-label="发送"
          :disabled="
            busy ||
            preparing ||
            running ||
            !writable ||
            (!draft.trim() && !files.length && !refs.length) ||
            !!error
          "
        >
          <Send />
        </button>
      </form>
      <footer>
        <button title="跳至顶部" aria-label="跳至顶部" @click="jump(false)">
          <ArrowUp />
        </button>
        <button
          v-if="
            fileTarget?.capabilities.some((c) =>
              [
                'input.files',
                'input.paths',
                'input.plugins',
                'input.apps',
              ].includes(c),
            )
          "
          title="引用项目路径"
          aria-label="引用项目路径"
          @click="reference"
        >
          <AtSign />
        </button>
        <button
          v-if="modelTarget && (canChoose || selection)"
          class="model-button"
          :class="{ specified: selection }"
          :title="selection?.model || '选择模型'"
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
          v-if="modelTarget && canManage"
          class="permission-button"
          :class="{ danger: highAccess }"
          :disabled="busy || !!error"
          :aria-label="'权限模式 · ' + permissionText"
          :title="permissionText"
          aria-haspopup="dialog"
          @click="choosePermissions()"
        >
          <ShieldCheck /><span>{{ permissionText }}</span>
        </button>
        <button
          v-if="canInspect"
          class="changes-button"
          :disabled="busy"
          aria-label="查看会话变更"
          title="查看会话变更与执行详情"
          @click="
            runtimeOpen = false;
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
      ref="toolDialog"
      aria-labelledby="input-tools-title"
      @cancel="toolPending && $event.preventDefault()"
      @close="closeTools"
    >
      <InputTools
        v-if="toolsOpen && toolStart && selected"
        :profile="profile"
        :thread="selected.id"
        :host="live"
        :cwd="selected.cwd ?? ''"
        :latest="toolStart.latest"
        :initial="toolStart.kind"
        :input="toolStart.input"
        :available="commandOptions"
        :persistent="saved && android"
        :memory="memory"
        :skills="!!fileTarget?.capabilities.includes('input.skills')"
        :slash="
          !!fileTarget?.capabilities.includes('input.slashSkills') && !draft
        "
        @save="memory = $event"
        @insert="insertTool"
        @revoke="revoke"
        @busy="toolPending = $event"
        @done="applied"
        @close="toolDialog?.close()"
      />
    </dialog>
    <dialog
      ref="fileDialog"
      aria-labelledby="fileTitle"
      @cancel="downloading && $event.preventDefault()"
      @close="filePreview = undefined"
    >
      <RemoteFile
        v-if="filePreview"
        v-model:downloading="downloading"
        :target="filePreview"
        :android="android"
        @close="fileDialog?.close()"
        @revoke="revoke"
      />
    </dialog>
    <dialog
      ref="diffDialog"
      class="diff-sheet"
      aria-labelledby="changes-title"
      @close="viewingChanges = false"
    >
      <div class="choices" v-if="viewingChanges">
        <button :class="{ primary: !runtimeOpen }" @click="runtimeOpen = false">
          文件变更</button
        ><button :class="{ primary: runtimeOpen }" @click="runtimeOpen = true">
          执行详情
        </button>
      </div>
      <template v-if="viewingChanges && runtimeOpen && selected">
        <div class="heading" id="changes-title">
          {{ title(selected)
          }}<button aria-label="关闭执行详情" @click="diffDialog?.close()">
            <X />
          </button>
        </div>
        <Runtime
          :profile="profile"
          :engine="engine"
          :thread="selected.id"
          :cwd="selected.cwd || ''"
          :show-goal="!!current?.capabilities.includes('thread.goal')"
          :activity="activity"
          :running="running && visible"
          @navigate="navigateAgent"
          @revoke="revoke"
        />
      </template>
      <Changes
        v-else-if="viewingChanges && selected"
        :profile="profile"
        :engine="engine"
        :thread="selected.id"
        :title="title(selected)"
        @close="diffDialog?.close()"
        @revoke="revoke"
      />
    </dialog>
    <dialog
      ref="permissionDialog"
      aria-labelledby="permissionTitle"
      @close="permissionTarget = undefined"
    >
      <PermissionPicker
        v-if="permissionTarget"
        v-bind="permissionTarget"
        :host="live"
        :selection="
          permissionTarget.thread ? permissionChoice?.value : newPermission
        "
        :initial="defaultPermission"
        :remember="!!permissionTarget.thread && !!permissionChoice?.remember"
        @close="permissionDialog?.close()"
        @apply="applyPermission"
        @report="reportPermission"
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
    <dialog
      ref="searchDialog"
      aria-labelledby="searchTitle"
      @close="searching = false"
    >
      <SearchThreads
        v-if="searching"
        :profile="profile"
        :engines="searchable"
        :engine="engine"
        :initial="query"
        :archived="archived"
        :busy="busy"
        :error="searchError"
        @close="searchDialog?.close()"
        @revoked="revoke"
        @select="openHit"
      />
    </dialog>
    <dialog
      ref="queueDialog"
      aria-labelledby="queueTitle"
      @close="queueOpen = queueWriting = false"
      @cancel="queueWriting && $event.preventDefault()"
    >
      <QueuePanel
        v-if="queueOpen && queueId && selected && queueMemory"
        :key="queueId"
        :profile="profile"
        :thread="selected.id"
        :name="title(selected)"
        :memory="queueMemory"
        v-model:draft="draft"
        @writing="queueWriting = $event"
        @revoke="revoke"
        @close="queueDialog?.close()"
      />
    </dialog>
    <dialog
      ref="actionsDialog"
      aria-labelledby="manageTitle"
      @close="actionTarget = undefined"
      @cancel="changing && $event.preventDefault()"
    >
      <ThreadActions
        v-if="actionTarget"
        :thread="actionTarget"
        :host="live"
        :blocked="changeBlocked"
        :can-fork="canCreate"
        @fork="forkFromList"
        @queue="showQueue(true)"
        :busy="changing"
        :error="changeError"
        @close="actionsDialog?.close()"
        @apply="applyChange"
      />
    </dialog>
    <dialog
      ref="forkDialog"
      aria-labelledby="forkTitle"
      @close="forkTarget = undefined"
      @cancel="forking && $event.preventDefault()"
    >
      <ForkThread
        v-if="forkTarget"
        :profile="forkTarget.profile"
        :source="forkTarget.source"
        :initial="forkTarget.initial"
        :latest="forkLatest"
        :points="points"
        :more="!!timeline.cursor"
        :older="historyPage"
        @update:busy="forking = $event"
        @close="forkDialog?.close()"
        @revoked="revoke"
        @created="openBranch"
      />
    </dialog>
    <dialog
      ref="newDialog"
      aria-labelledby="newThreadTitle"
      @close="newOpen = false"
      @cancel="creating && $event.preventDefault()"
    >
      <NewThread
        v-if="newOpen"
        :profile="profile"
        :host="live"
        :recent="rows"
        :current="selected"
        :native-projects="!!current?.capabilities.includes('project.list')"
        v-model:saving="creating"
        :start="startNew"
        :permission="newPermission"
        @permissions="choosePermissions(true)"
        @close="newDialog?.close()"
        @revoked="revoke"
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
      ref="updateDialog"
      aria-labelledby="updates-title"
      @cancel="updateLock && $event.preventDefault()"
      @close="updateOpen = false"
    >
      <UpdatePanel
        v-if="updateOpen"
        :blocked="busy || anyRunning"
        @close="updateDialog?.close()"
        @lock="updateLock = $event"
      />
    </dialog>
    <dialog
      ref="proxyDialog"
      aria-labelledby="proxyTitle"
      @cancel="proxyLock && $event.preventDefault()"
      @close="closeProxies"
    >
      <ProxyPanel
        v-if="proxyOpen"
        :profile="profile"
        :pairing="!live || adding"
        :address="!live || adding ? address : live"
        :pem="pem"
        :selected="pairProxy?.id"
        :blocked="anyRunning || busy"
        :viewer="!operator"
        @close="!proxyLock && proxyDialog?.close()"
        @lock="proxyLock = $event"
        @choose="pairProxy = $event"
        @changed="proxyChanged = true"
        @revoke="revoke"
      />
    </dialog>
    <dialog
      ref="accountDialog"
      :aria-labelledby="pluginOpen ? 'plugins-title' : 'accountTitle'"
      @close="
        accountOpen = false;
        pluginOpen = false;
      "
      @cancel="accountLock && $event.preventDefault()"
    >
      <PluginPanel
        v-if="pluginOpen && live && !revoked"
        :key="profile"
        :profile="profile"
        :host="live"
        :manage="feature('codex', 'plugins.manage')"
        :blocked="anyRunning || !!primary.operation.value"
        @revoke="revoke"
        @lock="accountLock = $event"
        @close="!accountLock && accountDialog?.close()"
      />
      <AccountPanel
        v-if="accountOpen && live && !revoked"
        :key="profile"
        :profile="profile"
        :host="live"
        :read="feature('codex', 'account.read')"
        :manage="feature('codex', 'account.manage')"
        :credits="feature('codex', 'account.credits')"
        :desktop="feature('agy', 'desktop.quota')"
        :blocked="anyRunning || !!primary.operation.value"
        @revoke="revoke"
        @lock="accountLock = $event"
        @close="!accountLock && accountDialog?.close()"
      />
    </dialog>
    <dialog
      ref="modal"
      @close="
        pairProxy = undefined;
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
        <button v-if="!removing" class="option" @click="showProxies">
          连接与诊断
        </button>
        <button
          v-if="
            !removing &&
            (feature('codex', 'account.read') ||
              feature('agy', 'desktop.quota'))
          "
          class="option"
          @click="
            accountOpen = true;
            accountDialog?.showModal();
          "
        >
          账号与额度
        </button>
        <button
          v-if="!removing && feature('codex', 'plugins.read')"
          class="option"
          @click="
            pluginOpen = true;
            accountDialog?.showModal();
          "
        >
          插件与共享扩展
        </button>
        <AlertSettings
          v-if="android && saved && operator && !revoked && !removing"
          :key="profile"
          :profile="profile"
          :busy="busy"
        />
        <LocalSettings
          v-if="android && saved && !revoked && !removing"
          :local="local"
          :operator="operator"
          :busy="busy"
        />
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
          的本地配对、草稿、阅读副本和待核对记录？桌面任务仍会继续，其他网关不受影响。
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
            pairProxy = undefined;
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
          <button
            type="button"
            class="option"
            aria-label="代理与连接检测"
            @click="showProxies"
          >
            代理与连接检测 · {{ pairProxy?.name ?? "直连" }}
          </button>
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
      <button
        class="option"
        v-if="android"
        :disabled="busy"
        @click="
          updateOpen = true;
          updateDialog?.showModal();
        "
      >
        版本与更新
      </button>
    </dialog>
  </div>
</template>
