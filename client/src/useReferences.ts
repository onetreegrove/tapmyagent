import { computed, nextTick, ref, watch, type Ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { referenceAt, insertPath } from "./project";

export function useReferences(
  target: () => { profile: string; engine: string; thread: string } | undefined,
  draft: Ref<string>,
  revoke: (message: string) => void,
) {
  const editor = ref<HTMLTextAreaElement>();
  const caret = ref<number>();
  const paths = ref<string[]>([]);
  const hint = ref("");
  const context = computed(target);
  watch(context, () => close());
  const token = computed(() =>
    context.value && caret.value !== undefined
      ? referenceAt(draft.value, caret.value)
      : undefined,
  );
  function close() {
    caret.value = undefined;
  }
  function locate() {
    const el = editor.value;
    caret.value =
      el && el.selectionStart === el.selectionEnd
        ? el.selectionStart
        : undefined;
  }
  async function replace(text: string, index: number) {
    const el = editor.value;
    draft.value = text;
    await nextTick();
    if (el && el === editor.value && text === draft.value) {
      el.focus();
      el.setSelectionRange(index, index);
      locate();
    }
  }
  function start() {
    const el = editor.value;
    if (!el || !context.value) return;
    if (token.value) {
      el.focus();
      return;
    }
    const left = draft.value.slice(0, el.selectionStart);
    const prefix = left + (/\S$/.test(left) ? " @" : "@");
    void replace(prefix + draft.value.slice(el.selectionEnd), prefix.length);
  }
  function choose(name: string) {
    const t = token.value;
    if (!t || !paths.value.includes(name)) return;
    const result = insertPath(draft.value, t.start, t.end, name);
    close();
    void replace(result.text, result.caret);
  }
  watch(
    token,
    (t, _, cleanup) => {
      paths.value = [];
      hint.value = "";
      const scope = context.value;
      if (!t || !scope) return;
      if (!t.query) {
        hint.value = "输入项目文件名或目录名";
        return;
      }
      hint.value = "正在搜索项目…";
      let active = true;
      const timer = window.setTimeout(async () => {
        try {
          const result = await invoke<string[]>("project_read", {
            ...scope,
            request: { kind: "paths", query: t.query },
          });
          if (!active) return;
          paths.value = result;
          hint.value = result.length ? "" : "没有匹配路径";
        } catch (e) {
          if (!active) return;
          const reason = e as { kind?: string; message?: string };
          if (reason.kind === "revoked") revoke(reason.message ?? "授权已失效");
          else hint.value = reason.message ?? "搜索失败，请重新输入";
        }
      }, 280);
      cleanup(() => {
        active = false;
        window.clearTimeout(timer);
      });
    },
    { flush: "sync" },
  );
  return { editor, context, paths, hint, locate, start, choose, close };
}
