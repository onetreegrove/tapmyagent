import { invoke } from "@tauri-apps/api/core";
import {
  computed,
  onBeforeUnmount,
  ref,
  shallowReactive,
  watch,
  type Ref,
} from "vue";
import type { Engine, Thread } from "./demo";
import { key } from "./useTurn";
import type { useTracks } from "./useTracks";

type Local = ReturnType<typeof useTracks>["tracking"]["value"];
type Source = { engine: string; data: Thread[]; problem?: string };
export type Task = {
  engine: string;
  thread: Thread;
  approval: boolean;
  input: boolean;
  check: boolean;
  attached: boolean;
  requests: number;
};
export const taskKey = (t: Task) =>
  key({ engine: t.engine, thread: t.thread.id });
export const attention = (t: Task) => t.approval || t.input || t.check;

export function mergeTasks(
  sources: Source[],
  local: Local,
  known: Map<string, Thread>,
) {
  const result = new Map<string, Task>();
  function include(engine: string, thread: Thread) {
    const flags = engine === "codex" ? (thread.status?.activeFlags ?? []) : [];
    const task = {
      engine,
      thread,
      approval: flags.includes("waitingOnApproval"),
      input: flags.includes("waitingOnUserInput"),
      check: false,
      attached: false,
      requests: 0,
    };
    result.set(taskKey(task), task);
    return task;
  }
  for (const s of sources) for (const t of s.data) include(s.engine, t);
  for (const { op, running, prompts } of local) {
    const id = key(op);
    const t =
      result.get(id) ??
      include(op.engine, {
        ...known.get(id),
        id: op.thread,
        status: undefined,
      });
    t.attached = running;
    t.check = !running;
    t.requests = prompts.length;
    if (prompts.length) {
      t.approval = prompts.some((p) => p.card.kind !== "input");
      t.input = prompts.some((p) => p.card.kind === "input");
    }
  }
  const priority = (t: Task) =>
    t.requests ? 0 : attention(t) ? 1 : t.attached ? 2 : 3;
  return Array.from(result.values()).sort(
    (a, b) =>
      priority(a) - priority(b) ||
      (b.thread.updatedAt ?? 0) - (a.thread.updatedAt ?? 0),
  );
}

export function useTasks(
  session: () => string,
  catalog: Ref<Engine[]>,
  tracking: Ref<Local>,
  revoke: (message: string) => void,
  browsing: () => boolean,
) {
  const sources = shallowReactive(new Map<string, Source>());
  const known = shallowReactive(new Map<string, Thread>());
  const opened = ref(false),
    loading = ref(false);
  const tasks = computed(() =>
    mergeTasks([...sources.values()], tracking.value, known),
  );
  const issues = computed(() =>
    [...sources.values()].flatMap((s) => (s.problem ? [s.problem] : [])),
  );
  const engines = computed(() =>
    catalog.value.filter(
      (e) =>
        ["codex", "agy"].includes(e.id) &&
        e.protocol === "agent-v1" &&
        e.status === "online" &&
        e.capabilities.includes("thread.list"),
    ),
  );
  let lastScan = 0;
  let generation = 0,
    timer: number | undefined;
  function schedule(delay = opened.value ? 10000 : 60000) {
    window.clearTimeout(timer);
    if (session() && !document.hidden && engines.value.length)
      timer = window.setTimeout(() => {
        if (!opened.value && browsing()) schedule(1000);
        else void refreshTasks();
      }, delay);
  }
  async function refreshTasks() {
    if (!session() || document.hidden || loading.value) return;
    const run = generation;
    window.clearTimeout(timer);
    loading.value = true;
    await Promise.all(
      engines.value.map(async (e) => {
        try {
          const page = await invoke<{ data: Thread[]; partial: boolean }>(
            "running_tasks",
            { profile: session(), engine: e.id },
          );
          if (run !== generation) return;
          sources.set(e.id, {
            engine: e.id,
            data: page.data,
            problem: page.partial
              ? e.name + " 会话过多，仅扫描了前 32 页"
              : undefined,
          });
        } catch (error) {
          if (run !== generation) return;
          const failure = error as { kind?: string; message?: string };
          if (failure.kind === "revoked") {
            revoke(failure.message ?? "授权已失效");
            return;
          }
          sources.set(e.id, {
            engine: e.id,
            data: sources.get(e.id)?.data ?? [],
            problem: e.name + " 未能刷新，结果可能过期",
          });
        }
      }),
    );
    if (run !== generation) return;
    loading.value = false;
    lastScan = Date.now();
    schedule();
  }
  function reset() {
    generation++;
    lastScan = 0;
    loading.value = false;
    window.clearTimeout(timer);
    sources.clear();
    known.clear();
  }
  watch(
    session,
    () => {
      reset();
      opened.value = false;
    },
    { flush: "sync" },
  );
  watch(
    () => [session(), ...engines.value.map((e) => e.id)].join("|"),
    () => {
      generation++;
      lastScan = 0;
      loading.value = false;
      for (const id of sources.keys())
        if (!engines.value.some((e) => e.id === id)) sources.delete(id);
      resume();
    },
    { immediate: true },
  );
  watch(opened, (open) => (open ? void refreshTasks() : schedule()));
  watch(
    () =>
      tracking.value.map((t) => key(t.op) + ":" + t.prompts.length).join("|"),
    (next, prev) => {
      if (!session()) return;
      const active = new Set(tracking.value.map((t) => key(t.op)));
      for (const id of known.keys()) if (!active.has(id)) known.delete(id);
      if (prev && prev !== next && !loading.value) {
        schedule(500);
      }
    },
  );
  function resume() {
    // Debounce visibility/online and yield to the active chat. Opening
    // the task picker still requests an immediate refresh.
    const remaining = Math.min(60000, lastScan + 60000 - Date.now());
    schedule(opened.value ? 0 : Math.max(1500, remaining));
  }
  document.addEventListener("visibilitychange", resume);
  window.addEventListener("online", resume);
  onBeforeUnmount(() => {
    reset();
    document.removeEventListener("visibilitychange", resume);
    window.removeEventListener("online", resume);
  });
  return { tasks, opened, loading, issues, refreshTasks, known };
}
