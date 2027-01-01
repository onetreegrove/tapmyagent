import { ref, onMounted, onBeforeUnmount } from "vue";
import { foregroundReads } from "./foreground";

type Task = () => Promise<void>;
const delays = [1000, 3000, 8000];

export function useRecovery(
  active: () => boolean,
  refresh: Task,
  revoke: (message?: string) => void,
  hasChat: () => boolean,
  syncChat: (current: () => boolean) => Promise<void>,
) {
  const busy = ref(false),
    error = ref(""),
    retryable = ref(false),
    delay = ref(0);
  let pending: Task | undefined, timer: number | undefined;
  let disposed = false;

  const sync = foregroundReads(
    () => !disposed && !document.hidden && !busy.value && active() && hasChat(),
    syncChat,
    revoke,
  );

  function cancel() {
    sync.cancel();
    window.clearTimeout(timer);
    delay.value = 0;
    pending = undefined;
    retryable.value = false;
  }

  async function run(task: Task, attempt = 0) {
    if (busy.value || disposed) return false;
    cancel();
    busy.value = true;
    error.value = "";
    try {
      await task();
      return true;
    } catch (e) {
      const failure = e as { kind?: string; message?: string };
      error.value = failure?.message || String(e);
      if (failure?.kind === "revoked") {
        revoke();
      } else if (failure?.kind === "transient" && active() && !disposed) {
        pending = task;
        retryable.value = true;
        if (attempt < delays.length && !document.hidden) {
          delay.value = delays[attempt] / 1000;
          timer = window.setTimeout(() => {
            delay.value = 0;
            if (!document.hidden && active() && pending)
              void run(pending, attempt + 1);
          }, delays[attempt]);
        }
      }
      return false;
    } finally {
      busy.value = false;
    }
  }

  function retry() {
    return run(pending ?? refresh);
  }
  function resume() {
    if (document.hidden) {
      sync.cancel();
      window.clearTimeout(timer);
      delay.value = 0;
    } else if (active() && !busy.value) {
      if (!hasChat() || error.value) void retry();
      else sync.schedule();
    }
  }
  onMounted(() => {
    window.addEventListener("online", resume);
    document.addEventListener("visibilitychange", resume);
  });
  onBeforeUnmount(() => {
    disposed = true;
    cancel();
    window.removeEventListener("online", resume);
    document.removeEventListener("visibilitychange", resume);
  });
  return { busy, error, delay, retryable, run, retry, sync };
}
