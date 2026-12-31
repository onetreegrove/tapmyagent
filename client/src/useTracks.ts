import { computed, shallowReactive, shallowRef } from "vue";
import { key, useTurn } from "./useTurn";

// A single journaled sender, plus independent subscriptions for tasks
// explicitly opened by the user. Never subscribe just to populate the list.
export function useTracks(...args: Parameters<typeof useTurn>) {
  const [target, nearEnd, scroll, finish, revoke] = args;
  const primary = useTurn(...args);
  type Track = typeof primary;
  const observers = shallowReactive(new Map<string, Track>());
  const last = shallowRef<Track>();
  const current = computed(() => observers.get(key(target())) ?? primary);
  const all = computed(() => [primary, ...observers.values()]);
  const anyRunning = computed(() => all.value.some((t) => t.running.value));
  const tracking = computed(() =>
    all.value.flatMap((t) => {
      const op = t.operation.value;
      return op?.thread
        ? [{ op, running: t.running.value, prompts: t.prompts.value }]
        : [];
    }),
  );
  async function observe(id: string) {
    const k = key(target());
    if (!id || primary.visible.value || observers.has(k)) return;
    const track = useTurn(
      target,
      nearEnd,
      scroll,
      finish,
      revoke,
      primary.permissions,
    );
    observers.set(k, track);
    last.value = undefined;
    try {
      await track.observe(id);
    } finally {
      if (observers.get(k) === track) {
        observers.delete(k);
        last.value = track;
      }
    }
  }
  function clearTurn(keepDrafts = false) {
    for (const t of all.value) {
      if (t.running.value) void t.pause()?.catch(() => {});
      t.clearTurn(keepDrafts);
    }
    observers.clear();
    last.value = undefined;
  }
  function send() {
    if (observers.has(key(target()))) return;
    last.value = undefined;
    return primary.send();
  }
  const result = computed(() =>
    last.value?.feedback.value ? last.value : primary,
  );
  return {
    primary,
    anyRunning,
    tracking,
    observe,
    clearTurn,
    send,
    draft: primary.draft,
    selection: primary.selection,
    recover: primary.recover,
    dismiss: primary.dismiss,
    operation: computed(() => current.value.operation.value),
    running: computed(() => current.value.running.value),
    visible: computed(() => current.value.visible.value),
    prompts: computed(() => current.value.prompts.value),
    supplement: computed(() => current.value.supplement.value),
    activeTicket: computed(() => current.value.activeTicket.value),
    controlNote: computed(() => current.value.controlNote.value),
    answering: computed(() => current.value.answering.value),
    activity: computed(() =>
      current.value.visible.value ? current.value.activity.value : [],
    ),
    replies: computed(() => current.value.replies.value),
    status: computed(() => current.value.status.value),
    feedback: computed(() => result.value.feedback.value),
    controlFeedback: computed(() => result.value.controlFeedback.value),
    answer: (...params: Parameters<Track["answer"]>) =>
      current.value.answer(...params),
    control: (...params: Parameters<Track["control"]>) =>
      current.value.control(...params),
    prioritize: (promptKey: string) => current.value.prioritize(promptKey),
    pause: () => current.value.pause(),
    pauseTask: (id: string) =>
      all.value
        .find((t) => t.operation.value && key(t.operation.value) === id)
        ?.pause(),
  };
}
