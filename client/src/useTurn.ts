import { appendActivity, type Activity } from "./runtime";
import type { Resource } from "./project";
import type { Attachment } from "./attachments";
import { Channel, invoke } from "@tauri-apps/api/core";
import { streamInterval } from "./messageWindow";
import { computed, nextTick, reactive, ref, shallowRef } from "vue";
import { usePermissions, type Permission, type Effective } from "./permissions";
import type { Page, Turn } from "./timeline";

type Target = {
  profile: string;
  engine: string;
  thread: string;
  revision?: string | null;
};
export const key = (t: Pick<Target, "engine" | "thread">) =>
  t.engine + ":" + t.thread;
const scopedKey = (t: Target) => t.profile + ":" + key(t);
export type ModelSelection = { model: string; effort?: string };
export type Pending = Target & {
  attachmentCount?: number;
  selection?: ModelSelection;
  text: string;
  clientId: string;
  turnId?: string;
  observing?: boolean;
};
export type NewProject = {
  cwd: string;
  projectId?: string;
  permission?: Permission;
};
type Creation = { project: NewProject; opened: (id: string) => void };
type Part = { id: string; text: string; user?: boolean; turn?: string };
export type Prompt = {
  key: string;
  turn: string;
  card: {
    kind: "steer" | "command" | "file" | "permissions" | "input";
    choices: string[];
    action?: string;
    command?: string;
    reason?: string;
    cwd?: string;
    environment?: string;
    permissions?: unknown;
    network?: unknown;
    root?: string;
    changes?: {
      path: string;
      kind: { type: string; move_path?: string };
      diff: string;
    }[];
    questions?: {
      id: string;
      header: string;
      question: string;
      isOther?: boolean;
      isSecret?: boolean;
      options?: { label: string; description: string }[] | null;
    }[];
  };
};
type Event =
  | { type: "activity"; row: Activity }
  | { type: "permission"; effective: Effective | null }
  | { type: "created"; thread: string }
  | { type: "steer"; key: string; turn: string; problem?: string }
  | ({ type: "prompt" } & Prompt)
  | { type: "resolved"; keys: string[] }
  | { type: "accepted"; turn: string; effective?: Effective | null }
  | { type: "record"; clientId: string }
  | {
      type: "snapshot";
      turn: string;
      items: Part[];
      effective?: Effective | null;
    }
  | { type: "delta" | "replace"; id: string; text: string }
  | { type: "reconnecting"; delay: number }
  | {
      type: "agy";
      ticket?: string | null;
      confirmed: boolean;
      partial: boolean;
      waiting: boolean;
      turn: string;
      items: Part[];
    }
  | { type: "waiting" };

export function useTurn(
  target: () => Target,
  nearEnd: () => boolean,
  scroll: () => void,
  finish: (page: Page<Turn>) => Promise<void>,
  revoke: (message: string) => void,
  permissions = usePermissions(target),
) {
  const drafts = reactive(new Map<string, string>());
  const media = reactive(new Map<string, Attachment[]>());
  const resources = reactive(new Map<string, Resource[]>());
  const refs = computed({
    get: () => resources.get(scopedKey(target())) ?? [],
    set: (list: Resource[]) => {
      const k = scopedKey(target());
      if (list.length) resources.set(k, list);
      else resources.delete(k);
    },
  });
  const files = computed({
    get: () => media.get(scopedKey(target())) ?? [],
    set: (list: Attachment[]) => {
      if (list.length) media.set(scopedKey(target()), list);
      else media.delete(scopedKey(target()));
    },
  });
  const draft = computed({
    get: () => drafts.get(scopedKey(target())) ?? "",
    set: (s: string) => drafts.set(scopedKey(target()), s),
  });
  const selections = reactive(new Map<string, ModelSelection>());
  const selection = computed({
    get: () => selections.get(scopedKey(target())),
    set: (value: ModelSelection | undefined) => {
      const id = scopedKey(target());
      if (value) selections.set(id, value);
      else selections.delete(id);
    },
  });
  const operation = ref<Pending>();
  const running = ref(false),
    status = ref(""),
    notice = ref(""),
    noticeTarget = ref("");
  const visible = computed(
    () =>
      !!operation.value && scopedKey(operation.value) === scopedKey(target()),
  );
  const activity = shallowRef<Activity[]>([]);
  const replies = shallowRef<Part[]>([]);
  const prompts = shallowRef<Prompt[]>([]);
  const supplement = shallowRef<Prompt>();
  const answering = ref(false);
  let epoch = 0;
  const agyTicket = ref<string>();
  const controlNote = ref("");
  const controlFeedback = ref(false);
  const controlling = ref(false);
  const activeTicket = computed(() =>
    visible.value && !controlling.value ? agyTicket.value : undefined,
  );
  async function control(
    ticket: string,
    action: "steer" | "stop",
    text?: string,
  ) {
    const op = operation.value;
    if (
      !ticket ||
      activeTicket.value !== ticket ||
      op?.engine !== "agy" ||
      !op.turnId ||
      !running.value
    )
      return;
    const run = epoch;
    controlling.value = true;
    agyTicket.value = undefined;
    controlNote.value =
      "等待 AGY 接收" + (action === "stop" ? "停止请求" : "追加指令") + "…";
    try {
      const result = await invoke<string>("control_agy", {
        profile: op.profile,
        control: {
          thread: op.thread,
          turn: op.turnId,
          key: ticket,
          action,
          text,
        },
      });
      if (run === epoch) controlNote.value = result;
    } catch (e) {
      if (run === epoch) controlNote.value = String(e);
    } finally {
      if (run === epoch) controlling.value = false;
    }
  }
  function clearPrompts() {
    agyTicket.value = undefined;
    prompts.value = [];
    supplement.value = undefined;
    answering.value = false;
  }
  function prioritize(promptKey: string) {
    if (!visible.value || answering.value) return;
    const list = prompts.value;
    const selected = list.find((p) => p.key === promptKey);
    if (selected && list[0] !== selected)
      prompts.value = [selected, ...list.filter((p) => p !== selected)];
  }
  async function answer(prompt: Prompt, decision: string, answers: string[]) {
    const op = operation.value;
    if (
      !visible.value ||
      !op ||
      op.engine !== "codex" ||
      op.turnId !== prompt.turn ||
      answering.value ||
      !running.value ||
      (prompts.value[0] ?? supplement.value)?.key !== prompt.key
    )
      return;
    const run = epoch;
    const interrupt = decision === "interrupt";
    if (interrupt) {
      if (prompt.card.kind !== "steer" || answers.length) return;
      controlNote.value = "正在请求中断 Codex 本轮…";
    }
    answering.value = true;
    try {
      await invoke("answer_codex", {
        profile: op.profile,
        answer: {
          thread: op.thread,
          turn: prompt.turn,
          key: prompt.key,
          decision,
          answers,
        },
      });
      if (interrupt) {
        if (
          run === epoch &&
          running.value &&
          supplement.value?.key === prompt.key
        ) {
          supplement.value = undefined;
          controlNote.value = "中断请求已受理，等待 Codex 确认结果…";
        }
        return;
      }
      if (run === epoch && decision === "steer") {
        status.value = "已补充到本轮";
        return;
      }
      if (run !== epoch || !prompts.value.some((p) => p.key === prompt.key))
        return;
      prompts.value = prompts.value.filter((p) => p.key !== prompt.key);
      status.value = "答复已发出，等待 Codex 更新…";
    } catch (e) {
      if (!interrupt) throw e;
      if (
        run === epoch &&
        running.value &&
        supplement.value?.key === prompt.key
      )
        controlNote.value = String(e);
    } finally {
      if (run === epoch) answering.value = false;
    }
  }
  let interrupted = false;
  function clearTurn(keepDrafts = false) {
    interrupted = false;
    epoch++;
    activity.value = [];
    permissions.clear(!keepDrafts);
    controlling.value = false;
    controlNote.value = "";
    controlFeedback.value = false;
    clearPrompts();
    running.value = false;
    operation.value = undefined;
    replies.value = [];
    status.value = "";
    notice.value = "";
    if (!keepDrafts) {
      const prefix = target().profile + ":";
      for (const map of [drafts, selections, media, resources])
        for (const id of map.keys()) if (id.startsWith(prefix)) map.delete(id);
    }
  }
  async function track(op: Pending, write: boolean, creation?: Creation) {
    if (running.value) return;
    interrupted = false;
    const run = ++epoch;
    activity.value = [];
    controlling.value = false;
    controlNote.value = "";
    controlFeedback.value = false;
    operation.value = op;
    notice.value = "";
    running.value = true;
    status.value = write ? "正在提交…" : "正在核对原会话…";
    const mentions =
      write && !creation ? resources.get(scopedKey(op)) : undefined;
    const uploads = write && !creation ? media.get(scopedKey(op)) : undefined;
    const choice = write && !creation ? permissions.take(op) : undefined;
    permissions.report(op);
    if (write && !creation) {
      drafts.delete(scopedKey(op));
      selections.delete(scopedKey(op));
      replies.value = [];
      await nextTick();
      if (run !== epoch) return;
      scroll();
    }
    const parts = new Map(replies.value.map((p) => [p.id, p]));
    let frame = 0,
      nextRender = 0;
    function render(time: number) {
      frame = 0;
      if (run !== epoch) return;
      // Keep accumulating all deltas, but bound full Markdown parses for
      // long replies. Terminal history bypasses this display-only throttle.
      if (time < nextRender) {
        frame = requestAnimationFrame(render);
        return;
      }
      const follow = visible.value && nearEnd();
      const latest = Array.from(parts.values());
      nextRender = time + streamInterval(latest.at(-1)?.text.length ?? 0);
      replies.value = latest;
      if (follow)
        void nextTick(() => {
          if (run === epoch && visible.value) scroll();
        });
    }
    // Bind the new id before processing any first-turn event. The IPC result
    // also carries it in case the channel callback arrives after the response.
    function created(id?: string) {
      if (!creation || !id || op.thread || !operation.value) return;
      operation.value.thread = id;
      creation.opened(id);
    }
    const events = new Channel<Event>();
    events.onmessage = (e) => {
      if (run !== epoch || !running.value || !operation.value) return;
      if (e.type === "activity") {
        if (operation.value.turnId === e.row.turn)
          activity.value = appendActivity(activity.value, e.row);
        return;
      }
      if (e.type === "permission") {
        permissions.report(op, e.effective);
        return;
      }
      if (e.type === "created") {
        created(e.thread);
        return;
      }
      if (e.type === "steer") {
        if (op.engine === "codex" && operation.value.turnId === e.turn) {
          controlNote.value = "";
          if (e.problem) status.value = e.problem;
          supplement.value = {
            key: e.key,
            turn: e.turn,
            card: {
              kind: "steer",
              choices: ["steer"],
              questions: [
                {
                  id: "text",
                  header: "",
                  question: "发送给当前运行中的 Codex 轮次",
                },
              ],
            },
          };
        }
        return;
      }
      if (e.type === "prompt") {
        if (
          op.engine === "codex" &&
          operation.value.turnId === e.turn &&
          !prompts.value.some((p) => p.key === e.key)
        ) {
          prompts.value = [...prompts.value, e];
        }
        return;
      }
      if (e.type === "resolved") {
        prompts.value = prompts.value.filter((p) => !e.keys.includes(p.key));
        status.value = "请求已处理，等待 Codex 更新…";
        return;
      }
      if (e.type === "record") {
        operation.value.clientId = e.clientId;
        return;
      }
      if (e.type === "reconnecting") {
        clearPrompts();
        if (op.engine === "codex") controlNote.value = "";
        status.value = "连接中断，" + e.delay + " 秒后核对";
        return;
      }
      if (e.type === "waiting") {
        status.value = "请在 Mac 上处理待确认操作";
        return;
      }
      if (e.type === "agy") {
        operation.value.turnId = e.turn;
        agyTicket.value = e.ticket ?? undefined;
        status.value = e.waiting
          ? "已有操作等待 AGY 接收"
          : op.observing && !e.partial
            ? "正在跟踪 AGY 本轮…"
            : e.partial
              ? "最新回复暂不完整，正在同步…"
              : !e.confirmed
                ? e.items.length
                  ? "正在回复，等待 AGY 回执…"
                  : "正在核对 AGY 回执…"
                : e.items.length
                  ? "已送达，正在回复…"
                  : "已送达，等待回复…";
        if (!e.partial) {
          parts.clear();
          for (const item of e.items) parts.set(item.id, item);
        }
      } else if (e.type === "accepted" || e.type === "snapshot") {
        if ("effective" in e) permissions.report(op, e.effective);
        operation.value.turnId = e.turn;
        status.value = "已受理，等待回复…";
        if (e.type === "snapshot") {
          parts.clear();
          for (const item of e.items) parts.set(item.id, item);
        }
      } else {
        status.value = "正在回复…";
        parts.set(e.id, {
          id: e.id,
          text:
            (e.type === "delta" ? (parts.get(e.id)?.text ?? "") : "") + e.text,
        });
      }
      if (!frame) frame = requestAnimationFrame(render);
    };
    try {
      const result = await invoke<{
        page: Page<Turn>;
        turn: string;
        created?: string;
      }>("send_turn", {
        request: {
          profile: op.profile,
          engine: op.engine,
          thread: op.thread,
          ...(creation ? { create: creation.project } : {}),
          ...(choice ? { permission: choice } : {}),
          revision: write ? op.revision : null,
          text: write ? op.text : null,
          ...(mentions?.length ? { refs: mentions } : {}),
          ...(uploads?.length
            ? { files: uploads.map(({ type, url }) => ({ type, url })) }
            : {}),
          ...(write && op.selection ? { selection: op.selection } : {}),
          observe: op.observing ? op.turnId : null,
        },
        events,
      });
      if (run !== epoch) return;
      if (op.attachmentCount) {
        media.delete(scopedKey(op));
        resources.delete(scopedKey(op));
      }
      created(result.created);
      if ("effectivePermission" in result.page)
        permissions.report(op, result.page.effectivePermission);
      const final = result.page.data.find((t) => t.id === result.turn);
      noticeTarget.value = scopedKey(op);
      controlFeedback.value =
        !!result.page.stoppedByHook ||
        (!!controlNote.value && final?.status === "completed");
      notice.value = result.page.stoppedByHook
        ? "AGY 本轮已停止"
        : final?.status === "completed"
          ? op.engine === "codex" && controlNote.value
            ? "本轮已完成，未确认中断"
            : controlNote.value
          : final?.status === "interrupted"
            ? "本轮已中断"
            : "本轮失败，请在 Mac 上检查";
      operation.value = undefined;
      replies.value = [];
      if (scopedKey(target()) === scopedKey(op)) {
        try {
          await finish(result.page);
        } catch {
          controlFeedback.value = false;
          notice.value = "本轮已结束，请刷新会话核对正文";
        }
      }
    } catch (e) {
      if (run !== epoch) return;
      const failure = e as {
        kind?: string;
        message?: string;
        created?: string;
      };
      if (failure?.kind === "revoked") {
        revoke(failure.message ?? "设备授权已失效，请在管理中断开并重新配对");
        return;
      }
      created(failure?.created);
      if (creation && !op.thread) {
        // Creation was never confirmed. Keep the form, never replay thread/start.
        operation.value = undefined;
        throw e;
      }
      if (op.observing) {
        operation.value = undefined;
        replies.value = [];
        noticeTarget.value = scopedKey(op);
        notice.value = failure.message ?? String(e);
        return;
      }
      let record: Omit<Pending, "profile"> | undefined;
      try {
        record = (
          await invoke<{ pending?: Omit<Pending, "profile"> }>("session_info", {
            profile: op.profile,
          })
        )?.pending;
        if (run === epoch)
          interrupted = !!record && failure?.kind === "transient";
      } catch {
        record = op;
      }
      if (run !== epoch) return;
      if (record) {
        media.delete(scopedKey(op));
        resources.delete(scopedKey(op));
        operation.value = { ...record, profile: op.profile };
        status.value =
          (failure?.message ?? "连接中断") + "。结果待核对，不会自动重发。";
      } else {
        operation.value = undefined;
        drafts.set(scopedKey(op), op.text);
        const requested = choice ?? creation?.project.permission;
        if (requested) permissions.restore(op, requested);
        if (op.selection) selections.set(scopedKey(op), op.selection);
        noticeTarget.value = scopedKey(op);
        notice.value = failure?.message ?? String(e);
      }
    } finally {
      cancelAnimationFrame(frame);
      if (run === epoch) {
        clearPrompts();
        running.value = false;
      }
    }
  }
  async function createThread(
    project: NewProject,
    message: string,
    opened: Creation["opened"],
  ) {
    const { profile, engine } = target();
    const text = message.trim();
    if (
      !profile ||
      engine !== "codex" ||
      !text ||
      running.value ||
      operation.value
    )
      throw Error("当前无法新建，请先核对正在发送的消息");
    await track({ profile, engine, thread: "", text, clientId: "" }, true, {
      project,
      opened,
    });
  }
  function send() {
    const text = draft.value.trim();
    const count = files.value.length + refs.value.length;
    if (
      (!text && !count) ||
      (count && target().engine !== "codex") ||
      running.value ||
      operation.value ||
      !target().thread
    )
      return;
    return track(
      {
        ...target(),
        text,
        ...(count ? { attachmentCount: count } : {}),
        selection: selection.value,
        clientId: "",
      },
      true,
    );
  }
  function observe(turnId: string) {
    if (
      running.value ||
      operation.value ||
      !["codex", "agy"].includes(target().engine) ||
      !target().thread ||
      !turnId
    )
      return;
    return track(
      { ...target(), turnId, clientId: "", text: "", observing: true },
      false,
    );
  }
  function recover() {
    if (operation.value && !running.value) return track(operation.value, false);
  }
  async function dismiss() {
    if (!operation.value || running.value) return;
    interrupted = false;
    const run = epoch;
    try {
      await invoke("dismiss_turn", {
        profile: operation.value.profile,
        clientId: operation.value.clientId,
      });
      if (run !== epoch) return;
      operation.value = undefined;
      replies.value = [];
    } catch (e) {
      if (run === epoch) status.value = String(e);
    }
  }
  return {
    permissions,
    drafts,
    files,
    refs,
    selections,
    operation,
    prompts,
    prioritize,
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
    createThread,
    recover,
    resumeInterrupted() {
      if (interrupted && operation.value?.profile === target().profile)
        return recover();
    },
    dismiss,
    clearTurn,
    controlFeedback,
    feedback: computed(() =>
      scopedKey(target()) === noticeTarget.value ? notice.value : "",
    ),
    pause: () => {
      const op = operation.value;
      if (op && running.value)
        return invoke("pause_turn", {
          profile: op.profile,
          engine: op.engine,
          thread: op.thread,
        });
    },
  };
}
