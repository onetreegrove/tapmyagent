import { invoke } from "@tauri-apps/api/core";
import { ref, shallowRef, watch } from "vue";
import type { ModelSelection } from "./useTurn";
import type { Timeline } from "./timeline";
import { queueKey, type QueueMemory } from "./queue";

type Editors = {
  drafts: Map<string, string>;
  selections: Map<string, ModelSelection>;
};
type Kind = "drafts" | "reading";
type Draft = {
  key: string;
  text?: string;
  selection?: ModelSelection;
  unknown?: QueueMemory["unknown"];
};
export type Copy = {
  engine: string;
  thread: string;
  title: string;
  time: number;
  messages: { user: boolean; text: string }[];
};
type RecordV1<T> = { profile: string; version: 1; items: T[] };
const size = (v: unknown) => new TextEncoder().encode(JSON.stringify(v)).length;
const scoped = (profile: string, id: string) =>
  id.startsWith(profile + ":") &&
  /^(agy|codex):.+/.test(id.slice(profile.length + 1));

export function collect(
  profile: string,
  maps: Editors,
  queues: Map<string, QueueMemory>,
) {
  const keys = new Set([...maps.drafts.keys(), ...maps.selections.keys()]);
  for (const [id, memory] of queues) {
    if (!memory.unknown) continue;
    const [owner, engine, thread] = JSON.parse(id);
    if (owner === profile) keys.add([owner, engine, thread].join(":"));
  }
  const items: Draft[] = [];
  for (const id of keys) {
    if (!scoped(profile, id)) continue;
    const key = id.slice(profile.length + 1);
    const text = maps.drafts.get(id),
      selection = maps.selections.get(id);
    const unknown = key.startsWith("codex:")
      ? queues.get(queueKey(profile, key.slice(6)))?.unknown
      : undefined;
    if (text || selection || unknown)
      items.push({ key, text, selection, unknown });
  }
  return items;
}

export function restoreDrafts(
  profile: string,
  items: Draft[],
  maps: Editors,
  queues: Map<string, QueueMemory>,
) {
  for (const item of items) {
    const id = profile + ":" + item.key;
    if (
      !scoped(profile, id) ||
      typeof item.key !== "string" ||
      (item.text !== undefined && typeof item.text !== "string") ||
      (item.selection &&
        (typeof item.selection.model !== "string" ||
          (item.selection.effort !== undefined &&
            typeof item.selection.effort !== "string"))) ||
      (item.unknown &&
        (!item.key.startsWith("codex:") ||
          typeof item.unknown.clientId !== "string" ||
          !["add", "delete"].includes(item.unknown.kind)))
    )
      throw Error("草稿格式异常");
  }
  for (const { key, text, selection, unknown } of items) {
    const id = profile + ":" + key;
    if (text && !maps.drafts.has(id)) maps.drafts.set(id, text);
    if (selection && !maps.selections.has(id))
      maps.selections.set(id, selection);
    if (unknown)
      queues.set(queueKey(profile, key.slice(6)), { count: 0, unknown });
  }
}

// Store displayable text only. Never restore a revision, permission or
// action from an offline snapshot. Keep newest messages within each limit.
export function cachePage(
  previous: Copy[],
  engine: string,
  thread: string,
  title: string,
  page: Timeline,
  time = Date.now(),
) {
  if (page.historyPartial) return previous;
  const messages: Copy["messages"] = [];
  let budget = 96 * 1024;
  outer: for (let r = page.rows.length - 1; r >= 0; r--) {
    const row = page.rows[r];
    for (let m = row.messages.length - 1; m >= 0; m--) {
      const { user, text } = row.messages[m];
      const msg = { user, text };
      budget -= size(msg) + 1;
      if (budget < 0 || messages.length >= 100) break outer;
      messages.unshift(msg);
    }
  }
  const items = previous.filter(
    (c) => c.engine !== engine || c.thread !== thread,
  );
  if (messages.length)
    items.unshift({
      engine,
      thread,
      title: title.slice(0, 200),
      time,
      messages,
    });
  items.splice(20);
  while (items.length && size(items) > 1024 * 1024 - 1024) items.pop();
  return items;
}

export function useLocal(
  maps: Editors,
  queues: Map<string, QueueMemory>,
  request: typeof invoke = invoke,
) {
  const draftsEnabled = ref(false),
    readingEnabled = ref(false);
  const copies = shallowRef<Copy[]>([]);
  const problems = ref({ drafts: "", reading: "" }),
    saving = ref(false);
  let profile = "",
    timer: ReturnType<typeof setTimeout> | undefined,
    dirty = false;
  let chain = Promise.resolve();
  const enabled = { drafts: draftsEnabled, reading: readingEnabled };
  function write(kind: Kind, clear = false) {
    const owner = profile;
    if (!owner) return chain;
    const items =
      kind === "drafts" ? collect(owner, maps, queues) : copies.value;
    const value = clear ? null : { version: 1, profile: owner, items };
    saving.value = true;
    const next = chain.then(async () => {
      try {
        if (kind === "drafts" && size(value) > 512 * 1024)
          throw Error("草稿超过 512 KiB，最近修改未保存，请缩短或清理草稿");
        await request("local_data", {
          profile: owner,
          kind,
          write: true,
          value,
        });
        if (owner === profile) problems.value[kind] = "";
      } catch (e) {
        if (owner === profile)
          problems.value[kind] =
            e instanceof Error
              ? e.message
              : clear
                ? "清除失败，请重试"
                : "无法加密保存，请重试";
      }
    });
    chain = next;
    void next.then(() => {
      if (chain === next) saving.value = false;
    });
    return next;
  }
  function flush() {
    clearTimeout(timer);
    if (!dirty) return chain;
    dirty = false;
    return write("drafts");
  }
  watch(
    [maps.drafts, maps.selections, queues],
    () => {
      if (!profile || !draftsEnabled.value) return;
      dirty = true;
      clearTimeout(timer);
      timer = setTimeout(flush, 250);
    },
    { deep: true, flush: "sync" },
  );
  function reset() {
    clearTimeout(timer);
    dirty = false;
    profile = "";
    draftsEnabled.value = readingEnabled.value = false;
    copies.value = [];
    problems.value = { drafts: "", reading: "" };
  }
  async function load(id: string) {
    reset();
    profile = id;
    if (!id) return;
    for (const kind of ["drafts", "reading"] as const) {
      try {
        const record = await request<RecordV1<Draft> | RecordV1<Copy> | null>(
          "local_data",
          { profile: id, kind, write: false, value: null },
        );
        if (profile !== id) return;
        if (record == null) continue;
        if (
          record.version !== 1 ||
          record.profile !== id ||
          !Array.isArray(record.items)
        )
          throw Error();
        if (kind === "drafts")
          restoreDrafts(id, record.items as Draft[], maps, queues);
        else {
          const items = record.items as Copy[];
          if (
            items.length > 20 ||
            items.some(
              (c) =>
                !["codex", "agy"].includes(c.engine) ||
                typeof c.thread !== "string" ||
                typeof c.title !== "string" ||
                !Number.isFinite(c.time) ||
                !Array.isArray(c.messages) ||
                c.messages.some(
                  (m) =>
                    typeof m.text !== "string" || typeof m.user !== "boolean",
                ),
            )
          )
            throw Error();
          copies.value = items;
        }
        enabled[kind].value = true;
      } catch {
        if (profile === id)
          problems.value[kind] =
            "本地记录损坏或版本不兼容，已停止读写。可清除后重新开启。";
      }
    }
  }
  function toggle(kind: Kind, on: boolean) {
    if (!profile) return;
    enabled[kind].value = on;
    if (kind === "drafts") {
      clearTimeout(timer);
      dirty = false;
    }
    if (kind === "reading" && !on) copies.value = [];
    return write(kind, !on);
  }
  function remember(
    engine: string,
    thread: string,
    title: string,
    page: Timeline,
  ) {
    if (!profile || !readingEnabled.value || page.historyPartial) return;
    copies.value = cachePage(copies.value, engine, thread, title, page);
    void write("reading");
  }
  function revoke() {
    void toggle("drafts", false);
    void toggle("reading", false);
    draftsEnabled.value = readingEnabled.value = false;
  }
  return {
    draftsEnabled,
    readingEnabled,
    copies,
    saving,
    problems,
    remember,
    toggle,
    load,
    reset,
    flush,
    revoke,
  };
}
