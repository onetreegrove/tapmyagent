import { ref } from "vue";

// Only read-only work goes through this scheduler. Never queue a send, a
// navigation or a retry of a user action when Android reports connectivity.
export function foregroundReads(
  active: () => boolean,
  read: (current: () => boolean) => Promise<void>,
  revoke: (message: string) => void,
) {
  const warning = ref("");
  let generation = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let reading = false;

  function cancel() {
    generation++;
    clearTimeout(timer);
    timer = undefined;
    reading = false;
    warning.value = "";
  }
  function schedule(wait = 180, attempt = 0) {
    if (reading) return;
    clearTimeout(timer);
    const token = generation;
    const current = () => token === generation && active();
    timer = setTimeout(async () => {
      timer = undefined;
      if (!current()) return;
      reading = true;
      let retry = false;
      try {
        await read(current);
        if (current()) warning.value = "";
      } catch (error) {
        if (token !== generation) return;
        const e = error as { kind?: string; message?: string };
        if (e?.kind === "revoked") {
          revoke(e.message || "设备授权已失效");
          return;
        }
        if (!current()) return;
        retry = e?.kind === "transient" && attempt < 2;
        if (!retry) warning.value = e?.message || "暂时无法同步当前会话";
      } finally {
        if (token === generation) {
          reading = false;
          if (retry && current())
            schedule(attempt === 0 ? 1000 : 4000, attempt + 1);
        }
      }
    }, wait);
  }
  return { cancel, schedule, warning };
}

// A real return to the app must always sync, even when it follows a network
// signal immediately. Ignore only redundant online/default-route reports.
export function wakeSignals(
  profile: () => string,
  hidden: () => boolean,
  wake: () => void,
  pause: () => void,
  now = () => performance.now(),
) {
  let last = -Infinity;
  let owner = "";
  function resume() {
    if (hidden() || !profile()) return;
    owner = profile();
    last = now();
    wake();
  }
  function visibility() {
    if (hidden()) pause();
    else resume();
  }
  function network(source: string) {
    if (!source || source !== profile() || hidden()) return;
    if (owner === source && now() - last < 800) return;
    resume();
  }
  return { visibility, network, online: () => network(profile()) };
}
