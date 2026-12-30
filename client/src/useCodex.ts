import { Channel, invoke } from "@tauri-apps/api/core";
import { computed, nextTick, reactive, ref, shallowRef } from "vue";
import type { Page, Turn } from "./timeline";

export type Pending = {
  thread: string;
  text: string;
  clientId: string;
  turnId?: string;
};
type Part = { id: string; text: string };
type Event =
  | { type: "accepted"; turn: string }
  | { type: "record"; clientId: string }
  | { type: "snapshot"; turn: string; items: Part[] }
  | { type: "delta" | "replace"; id: string; text: string }
  | { type: "reconnecting"; delay: number }
  | { type: "waiting" };

export function useCodex(
  target: () => string,
  nearEnd: () => boolean,
  scroll: () => void,
  finish: (page: Page<Turn>) => Promise<void>,
  revoke: (message: string) => void,
) {
  const drafts = reactive(new Map<string, string>());
  const draft = computed({
    get: () => drafts.get(target()) ?? "",
    set: (s: string) => drafts.set(target(), s),
  });
  const operation = ref<Pending>();
  const running = ref(false),
    status = ref(""),
    notice = ref(""),
    noticeTarget = ref("");
  const visible = computed(() => operation.value?.thread === target());
  const replies = shallowRef<Part[]>([]);
  let epoch = 0;
  function clearTurn() {
    epoch++;
    running.value = false;
    operation.value = undefined;
    replies.value = [];
    status.value = "";
    notice.value = "";
    drafts.clear();
  }
  async function track(op: Pending, write: boolean) {
    if (running.value) return;
    const run = ++epoch;
    operation.value = op;
    notice.value = "";
    running.value = true;
    status.value = write ? "正在提交…" : "正在核对原会话…";
    if (write) {
      drafts.delete(op.thread);
      replies.value = [];
      await nextTick();
      if (run !== epoch) return;
      scroll();
    }
    const parts = new Map(replies.value.map((p) => [p.id, p.text]));
    let frame = 0;
    function render() {
      frame = 0;
      if (run !== epoch) return;
      const follow = visible.value && nearEnd();
      replies.value = Array.from(parts, ([id, text]) => ({ id, text }));
      if (follow)
        void nextTick(() => {
          if (run === epoch && visible.value) scroll();
        });
    }
    const events = new Channel<Event>();
    events.onmessage = (e) => {
      if (run !== epoch || !running.value || !operation.value) return;
      if (e.type === "record") {
        operation.value.clientId = e.clientId;
        return;
      }
      if (e.type === "reconnecting") {
        status.value = "连接中断，" + e.delay + " 秒后核对";
        return;
      }
      if (e.type === "waiting") {
        status.value = "请在 Mac 上处理待确认操作";
        return;
      }
      if (e.type === "accepted" || e.type === "snapshot") {
        operation.value.turnId = e.turn;
        status.value = "已受理，等待回复…";
        if (e.type === "snapshot") {
          parts.clear();
          for (const item of e.items) parts.set(item.id, item.text);
        }
      } else {
        status.value = "正在回复…";
        parts.set(
          e.id,
          (e.type === "delta" ? (parts.get(e.id) ?? "") : "") + e.text,
        );
      }
      if (!frame) frame = requestAnimationFrame(render);
    };
    try {
      const result = await invoke<{ page: Page<Turn>; turn: string }>(
        "codex_turn",
        {
          thread: op.thread,
          text: write ? op.text : null,
          events,
        },
      );
      if (run !== epoch) return;
      const final = result.page.data.find((t) => t.id === result.turn);
      noticeTarget.value = op.thread;
      notice.value =
        final?.status === "completed"
          ? ""
          : final?.status === "interrupted"
            ? "本轮已中断"
            : "本轮失败，请在 Mac 上检查";
      operation.value = undefined;
      replies.value = [];
      if (target() === op.thread) {
        try {
          await finish(result.page);
        } catch {
          notice.value = "本轮已结束，请刷新会话核对正文";
        }
      }
    } catch (e) {
      if (run !== epoch) return;
      const failure = e as { kind?: string; message?: string };
      if (failure?.kind === "revoked") {
        revoke(failure.message ?? "设备授权已失效，请在管理中断开并重新配对");
        return;
      }
      let record: Pending | undefined;
      try {
        record = (await invoke<{ pending?: Pending }>("session_info"))?.pending;
      } catch {
        record = op;
      }
      if (run !== epoch) return;
      if (record) {
        operation.value = record;
        status.value =
          (failure?.message ?? "连接中断") + "。结果待核对，不会自动重发。";
      } else {
        operation.value = undefined;
        drafts.set(op.thread, op.text);
        noticeTarget.value = op.thread;
        notice.value = failure?.message ?? String(e);
      }
    } finally {
      cancelAnimationFrame(frame);
      if (run === epoch) running.value = false;
    }
  }
  function send() {
    const text = draft.value.trim();
    if (!text || running.value || operation.value || !target()) return;
    return track({ thread: target(), text, clientId: "" }, true);
  }
  function recover() {
    if (operation.value && !running.value) return track(operation.value, false);
  }
  async function dismiss() {
    if (!operation.value || running.value) return;
    try {
      await invoke("dismiss_turn", { clientId: operation.value.clientId });
      operation.value = undefined;
      replies.value = [];
    } catch (e) {
      status.value = String(e);
    }
  }
  return {
    operation,
    running,
    visible,
    replies,
    status,
    draft,
    send,
    recover,
    dismiss,
    clearTurn,
    feedback: computed(() =>
      target() === noticeTarget.value ? notice.value : "",
    ),
    pause: () => invoke("pause_turn"),
  };
}
