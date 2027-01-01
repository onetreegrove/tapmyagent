import { Channel, invoke } from "@tauri-apps/api/core";
import { watch, type Ref } from "vue";

function bindFocus(
  profile: string,
  thread: string | null,
  notify: (event: string) => void,
) {
  const events = new Channel<string>();
  events.onmessage = notify;
  return invoke<void>("focus_codex", { profile, thread, events });
}

// Serialize only the changes of focus. Rust acknowledges the selection
// immediately and prepares the subscription in the background.
export function useCodexFocus(
  profile: Ref<string>,
  selected: () => string | undefined,
  refresh: () => void,
  revoke: () => void,
  bind = bindFocus,
) {
  let changes = Promise.resolve();
  watch(
    [profile, selected],
    ([owner, thread], _, cleanup) => {
      if (!owner || !thread) return;
      let active = true;
      let started = false;
      const send = (id: string | null) => {
        changes = changes
          .then(async () => {
            if (id && !active) return;
            started = true;
            await bind(owner, id, (event) => {
              if (!active || profile.value !== owner || selected() !== id) return;
              if (event === "revoked") revoke();
              else if (event === "changed") refresh();
            });
          })
          .catch(() => {
            // Sending still has the full validated path when preparation fails.
          });
      };
      // Skip intermediate rows during rapid navigation.
      const timer = setTimeout(() => send(thread), 120);
      cleanup(() => {
        active = false;
        clearTimeout(timer);
        if (started) send(null);
      });
    },
    { immediate: true },
  );
}
