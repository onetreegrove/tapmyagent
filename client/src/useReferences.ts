import { computed, nextTick, ref, watch, type Ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { inputToken, insertPath, type Resource } from "./project";

export function useReferences(
  target: () =>
    | {
        profile: string;
        engine: string;
        thread: string;
        capabilities: string[];
      }
    | undefined,
  draft: Ref<string>,
  refs: Ref<Resource[]>,
  revoke: (message: string) => void,
) {
  const editor = ref<HTMLTextAreaElement>();
  const caret = ref<number>();
  const resources = ref<Resource[]>([]);
  const paths = ref<string[]>([]);
  const hint = ref("");
  const context = computed(target);
  watch(context, () => close());
  const token = computed(() =>
    context.value && caret.value !== undefined
      ? inputToken(draft.value, caret.value)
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
  function select(item: Resource) {
    const t = token.value;
    if (!t || !resources.value.includes(item)) return;
    if (refs.value.length >= 16) {
      hint.value = "最多引用 16 项";
      return;
    }
    if (!refs.value.some((r) => r.path === item.path))
      refs.value = [...refs.value, item];
    close();
    void replace(
      draft.value.slice(0, t.start) + draft.value.slice(t.end),
      t.start,
    );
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
      resources.value = [];
      hint.value = "";
      const scope = context.value;
      if (!t || !scope) return;
      const { capabilities, ...identity } = scope;
      const codex = scope.engine === "codex";
      const has = (cap: string) => capabilities.includes(cap);
      const sources: Resource["source"][] = [];
      if (t.trigger === "@" && codex) {
        if (has("input.apps")) sources.push("app");
        if (has("input.plugins")) sources.push("plugin");
      }
      if (t.trigger === "$" && codex && has("input.skills"))
        sources.push("skill");
      const slash = t.trigger === "/" && !codex && has("input.slashSkills");
      const files =
        t.trigger === "@" && has(codex ? "input.files" : "input.paths");
      if (!sources.length && !slash && !files) return;
      if (!t.query && files && !sources.length) {
        hint.value = "输入项目文件名或目录名";
        return;
      }
      hint.value = "正在搜索…";
      let active = true;
      const timer = window.setTimeout(async () => {
        const jobs: Promise<void>[] = [];
        if (slash || (files && t.query))
          jobs.push(
            invoke<string[]>("project_read", {
              ...identity,
              request: { kind: slash ? "slash" : "paths", query: t.query },
            }).then((rows) => {
              if (active) paths.value = rows;
            }),
          );
        for (const source of sources) {
          jobs.push(
            invoke<Resource[]>("input_resources", {
              profile: identity.profile,
              thread: identity.thread,
              source,
              query: t.query,
            }).then((rows) => {
              if (active) resources.value.push(...rows);
            }),
          );
        }
        const results = await Promise.allSettled(jobs);
        if (!active) return;
        let failed = false;
        for (const result of results)
          if (result.status === "rejected") {
            if (result.reason?.kind === "revoked") {
              revoke(result.reason.message ?? "授权已失效");
              return;
            }
            failed = true;
          }
        hint.value = failed
          ? "部分来源不可用，请重试"
          : resources.value.length || paths.value.length
            ? slash
              ? "AGY 命令"
              : t.trigger === "$"
                ? "引用技能"
                : "引用项目资源"
            : "没有匹配项";
      }, 280);
      cleanup(() => {
        active = false;
        window.clearTimeout(timer);
      });
    },
    { flush: "sync" },
  );
  return {
    editor,
    context,
    paths,
    resources,
    select,
    hint,
    locate,
    start,
    choose,
    close,
  };
}
