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
  request: typeof invoke = invoke,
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
  type Source = "files" | "app" | "plugin" | "skill" | "slash";
  const preferred = ref<Source>("files");
  const sources = computed(() => {
    const scope = context.value;
    const active = token.value;
    const choices: Source[] = [];
    if (!scope || !active) return choices;
    const codex = scope.engine === "codex";
    const has = (cap: string) => scope.capabilities.includes(cap);
    if (active.trigger === "@") {
      if (has(codex ? "input.files" : "input.paths")) choices.push("files");
      if (codex && has("input.apps")) choices.push("app");
      if (codex && has("input.plugins")) choices.push("plugin");
    } else if (active.trigger === "$" && codex && has("input.skills")) {
      choices.push("skill");
    } else if (active.trigger === "/" && !codex && has("input.slashSkills")) {
      choices.push("slash");
    }
    return choices;
  });
  const source = computed(() =>
    sources.value.includes(preferred.value)
      ? preferred.value
      : sources.value[0],
  );
  const retry = ref(0);
  const failed = ref(false);
  function switchSource(value: Source) {
    if (sources.value.includes(value)) preferred.value = value;
  }
  function close() {
    caret.value = undefined;
    preferred.value = "files";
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
    locate();
    if (token.value?.trigger === "@") {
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
  // Only fetch the visible source. An app or plugin catalog must never
  // hold up the project list, and a late response must not replace a new query.
  watch(
    [token, source, retry],
    ([t, selected], _, cleanup) => {
      paths.value = [];
      resources.value = [];
      hint.value = "";
      failed.value = false;
      const scope = context.value;
      if (!t || t.trigger !== "@") preferred.value = "files";
      if (!t || !scope || !selected) return;
      const { profile, engine, thread } = scope;
      let active = true;
      hint.value = "正在搜索…";
      const timer = setTimeout(
        async () => {
          try {
            if (selected === "files" || selected === "slash") {
              const rows = await request<string[]>("project_read", {
                profile,
                engine,
                thread,
                request: {
                  kind: selected === "slash" ? "slash" : "paths",
                  query: t.query,
                },
              });
              if (!active) return;
              paths.value = rows;
            } else {
              const rows = await request<Resource[]>("input_resources", {
                profile,
                thread,
                source: selected,
                query: t.query,
              });
              if (!active) return;
              resources.value = rows;
            }
            hint.value =
              resources.value.length || paths.value.length
                ? selected === "slash"
                  ? "AGY 命令"
                  : selected === "skill"
                    ? "引用技能"
                    : ""
                : t.query
                  ? "没有匹配项"
                  : "暂无候选项，请输入名称搜索";
          } catch (error) {
            if (!active) return;
            const e = error as { kind?: string; message?: string };
            if (e?.kind === "revoked") {
              revoke(e.message ?? "授权已失效");
              return;
            }
            hint.value = e?.message || "搜索失败，请重试";
            failed.value = true;
          }
        },
        t.query ? 160 : 0,
      );
      cleanup(() => {
        active = false;
        clearTimeout(timer);
      });
    },
    { flush: "sync" },
  );
  return {
    editor,
    context,
    source,
    sources,
    switchSource,
    failed,
    retry: () => retry.value++,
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
