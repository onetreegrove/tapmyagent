import { ref, computed, type Ref } from "vue";
import { invoke } from "@tauri-apps/api/core";

export type Entry = { id: string; clientId: string; text: string | null };
type Edit =
  | { kind: "add"; clientId: string; turn: string; text: string }
  | ({ kind: "delete" } & Entry);
type View = { entries: Entry[]; active?: string; state?: "running" | "ended" };
export type QueueMemory = { unknown?: Edit; tracked?: string; count: number };
export function queueKey(profile: string, thread: string) {
  return JSON.stringify([profile, "codex", thread]);
}

function newId() {
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 15) | 64;
  b[8] = (b[8] & 63) | 128;
  return Array.from(
    b,
    (n, i) =>
      ([4, 6, 8, 10].includes(i) ? "-" : "") + n.toString(16).padStart(2, "0"),
  ).join("");
}

export function useQueue(
  profile: string,
  thread: string,
  memory: QueueMemory,
  draft: Ref<string>,
  revoke: (message: string) => void,
  request: typeof invoke = invoke,
) {
  const entries = ref<Entry[]>([]),
    active = ref<string>(),
    problem = ref(""),
    notice = ref("");
  const loading = ref(false),
    writing = ref(false),
    ready = ref(false);
  const available = computed(
    () => ready.value && !loading.value && !writing.value && !memory.unknown,
  );
  let generation = 0;
  function invalidate() {
    generation++;
    ready.value = false;
    loading.value = false;
  }
  async function sync() {
    if (writing.value || loading.value) return;
    const epoch = ++generation;
    loading.value = true;
    ready.value = false;
    problem.value = "";
    const pending = memory.unknown;
    try {
      const state = await request<View>("thread_queue", {
        profile,
        thread,
        action: { kind: "sync", check: pending?.clientId ?? memory.tracked },
      });
      if (epoch !== generation) return;
      entries.value = state.entries;
      memory.count = state.entries.length;
      active.value = state.active;
      if (state.state) {
        memory.tracked =
          state.state === "running"
            ? (pending?.clientId ?? memory.tracked)
            : undefined;
        memory.unknown = undefined;
        notice.value =
          state.state === "running"
            ? "该消息已在执行中"
            : "该消息所在轮次已结束";
      } else if (pending) {
        const present = state.entries.find(
          (e) => e.clientId === pending.clientId,
        );
        if (present) {
          memory.unknown = undefined;
          if (pending.kind === "add") memory.tracked = pending.clientId;
          notice.value =
            pending.kind === "add"
              ? "已核对，消息已入队"
              : "消息仍在队列中，请核对后再操作";
        }
      }
      ready.value = true;
    } catch (e) {
      if (epoch !== generation) return;
      const err = e as { kind?: string; message?: string };
      if (err?.kind === "revoked") revoke(err.message ?? "授权已失效");
      else
        problem.value = err?.message || "无法同步队列，请检查 Codex 版本和网络";
    } finally {
      if (epoch === generation) loading.value = false;
    }
  }
  async function edit(action: Edit, restore = false) {
    if (!available.value) return;
    if (restore && (!action.text || draft.value)) return;
    const before = draft.value;
    writing.value = true;
    ready.value = false;
    problem.value = notice.value = "";
    let failed = "";
    try {
      await request("thread_queue", { profile, thread, action });
      if (action.kind === "add") {
        if (draft.value === before) draft.value = "";
        notice.value = "消息已入队";
        memory.tracked = action.clientId;
        memory.count++;
      } else {
        if (memory.tracked === action.clientId) memory.tracked = undefined;
        memory.count = Math.max(0, memory.count - 1);
        notice.value = "已撤回";
        if (restore && action.text && !draft.value) {
          draft.value = action.text;
          notice.value = "已移回输入框";
        }
      }
    } catch (e) {
      const err = e as { kind?: string; message?: string };
      if (err?.kind === "revoked") {
        revoke(err.message ?? "授权已失效");
        return;
      }
      if (!err?.kind || err.kind === "unknown") {
        memory.unknown = action;
        if (action.kind === "add" && draft.value === before) draft.value = "";
      } else failed = err.message || "队列操作未提交，请同步后重试";
    } finally {
      writing.value = false;
    }
    await sync();
    if (failed) notice.value = failed;
  }
  const valid = computed(
    () =>
      !!active.value &&
      available.value &&
      !!draft.value.trim() &&
      !draft.value.includes("\0") &&
      new TextEncoder().encode(draft.value.trim()).length <= 65536,
  );
  function add() {
    if (valid.value && active.value)
      return edit({
        kind: "add",
        turn: active.value,
        clientId: newId(),
        text: draft.value.trim(),
      });
  }
  function withdraw(row: Entry, restore = false) {
    if (entries.value.includes(row))
      return edit(
        { kind: "delete", id: row.id, clientId: row.clientId, text: row.text },
        restore,
      );
  }
  return {
    invalidate,
    sync,
    entries,
    active,
    problem,
    notice,
    loading,
    writing,
    ready,
    available,
    valid,
    add,
    withdraw,
  };
}
