import { onMounted, onBeforeUnmount, watch, type Ref } from "vue";
import { onBackButtonPress } from "@tauri-apps/api/app";

export function useMobile(
  android: boolean,
  drawer: Ref<boolean>,
  dialogs: Ref<HTMLDialogElement | undefined>[],
  busy: Ref<boolean>,
) {
  const viewport = window.visualViewport;
  function fit() {
    if (!viewport || viewport.scale !== 1) return;
    document.documentElement.style.setProperty(
      "--screen",
      viewport.height + "px",
    );
    const field = document.activeElement;
    if (field?.matches("input, textarea"))
      field.scrollIntoView({ block: "nearest" });
  }
  const opened = () => dialogs.find((dialog) => dialog.value?.open)?.value;
  function dismiss() {
    const modal = opened();
    if (modal) {
      if (!busy.value) modal.close();
    } else drawer.value = false;
  }
  function escape(e: KeyboardEvent) {
    if (e.key === "Escape" && !opened()) drawer.value = false;
  }
  onMounted(() => {
    fit();
    viewport?.addEventListener("resize", fit);
    window.addEventListener("keydown", escape);
  });
  onBeforeUnmount(() => {
    viewport?.removeEventListener("resize", fit);
    window.removeEventListener("keydown", escape);
  });
  // With no overlay, give the system its normal back behavior.
  if (android) {
    const open = new MutationObserver(() => sync());
    let listening = false;
    let listener: ReturnType<typeof onBackButtonPress> | undefined;
    function sync() {
      const active = drawer.value || !!opened();
      if (active === listening) return;
      listening = active;
      if (active) listener = onBackButtonPress(dismiss);
      else remove();
    }
    function remove() {
      void listener?.then((handle) => handle.unregister());
      listener = undefined;
    }
    onMounted(() => {
      for (const modal of dialogs)
        if (modal.value)
          open.observe(modal.value, {
            attributes: true,
            attributeFilter: ["open"],
          });
    });
    watch(drawer, sync);
    onBeforeUnmount(() => {
      open.disconnect();
      remove();
    });
  }
}
