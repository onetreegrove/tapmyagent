<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { label, type Permission } from "./permissions";
import { Folder, Send, ShieldCheck, X } from "lucide-vue-next";
import type { Thread } from "./demo";
import type { NewProject } from "./useTurn";

type Root = NewProject & { name?: string };
const props = defineProps<{
  profile: string;
  host: string;
  nativeProjects: boolean;
  permission?: Permission;
  recent: Thread[];
  current?: Thread;
  start: (project: NewProject, message: string) => Promise<void>;
}>();
const emit = defineEmits<{ permissions: []; close: []; revoked: [string] }>();
const roots = ref<Root[]>([]);
const loading = ref(false);
const saving = defineModel<boolean>("saving", { required: true });
const problem = ref("");
const warning = ref("");
const uncertain = ref(false);
const message = ref("");
const cwd = ref("");
const picked = ref<Root>();
const key = (p: Root) => JSON.stringify([p.projectId, p.cwd]);
const choices = computed(() => {
  const all = new Map<string, Root>();
  for (const p of roots.value) all.set(key(p), p);
  for (const row of props.recent) {
    if (!row.cwd?.startsWith("/")) continue;
    const entry = {
      cwd: row.cwd,
      projectId: props.nativeProjects
        ? (row.projectId ?? undefined)
        : undefined,
    };
    if (!all.has(key(entry))) all.set(key(entry), entry);
  }
  const term = picked.value ? "" : cwd.value.trim().toLowerCase();
  return Array.from(all.values()).filter((p) =>
    (p.cwd + " " + (p.name ?? "")).toLowerCase().includes(term),
  );
});
function choose(p: Root) {
  if (!uncertain.value) problem.value = "";
  picked.value = p;
  cwd.value = p.cwd;
}
onMounted(async () => {
  if (props.current?.cwd?.startsWith("/"))
    choose({
      cwd: props.current.cwd,
      projectId: props.nativeProjects
        ? (props.current.projectId ?? undefined)
        : undefined,
    });
  if (!props.nativeProjects) return;
  loading.value = true;
  try {
    roots.value = await invoke<Root[]>("codex_projects", {
      profile: props.profile,
    });
  } catch (e) {
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked")
      emit("revoked", failure.message ?? "授权已失效");
    else
      warning.value = "项目列表加载失败。可选择最近目录或填写 Mac 绝对路径。";
  } finally {
    loading.value = false;
  }
});
// A manual edit must never carry a previous project's id into a new path.
function editPath() {
  picked.value = undefined;
  if (!uncertain.value) problem.value = "";
}
const path = computed(
  () =>
    picked.value?.cwd ??
    (cwd.value.trim().replace(/\/+$/, "") ||
      (cwd.value.trim() === "/" ? "/" : "")),
);
const valid = computed(
  () => path.value.startsWith("/") && message.value.trim() && !uncertain.value,
);
async function submit() {
  if (saving.value || !valid.value) return;
  if (new TextEncoder().encode(message.value.trim()).length > 65536) {
    problem.value = "首条消息最多 64 KiB";
    return;
  }
  problem.value = "";
  saving.value = true;
  try {
    await props.start(
      {
        cwd: path.value,
        ...(picked.value?.projectId
          ? { projectId: picked.value.projectId }
          : {}),
      },
      message.value.trim(),
    );
  } catch (e) {
    const failure = e as { kind?: string; message?: string };
    uncertain.value = failure?.kind === "creationUnknown";
    problem.value = failure?.message || String(e);
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <div class="heading" id="newThreadTitle">
      新建 Codex 会话
      <button
        type="button"
        :disabled="saving"
        aria-label="关闭新建会话"
        @click="emit('close')"
      >
        <X />
      </button>
    </div>
    <p class="host">{{ host }}</p>
    <fieldset :disabled="saving">
      <label
        >Mac 工作目录
        <input
          v-model="cwd"
          placeholder="搜索项目或输入绝对路径"
          autocapitalize="off"
          :spellcheck="false"
          @input="editPath"
        />
      </label>
      <div class="roots" v-if="choices.length">
        <button
          type="button"
          v-for="p in choices"
          :key="key(p)"
          :aria-pressed="!!picked && key(p) === key(picked)"
          @click="choose(p)"
        >
          <Folder />
          <div>
            <b>{{
              p.name || p.cwd.split("/").filter(Boolean).at(-1) || "/"
            }}</b>{{ p.cwd }}
          </div>
        </button>
      </div>
      <p v-if="loading || warning" role="status">
        {{ loading ? "正在读取项目…" : warning }}
      </p>
      <button
        type="button"
        class="permission-button"
        :class="{ danger: permission?.mode === 'full' }"
        :disabled="uncertain"
        @click="emit('permissions')"
      >
        <ShieldCheck />权限 · {{ label(permission, true) }}
      </button>
      <label
        >首条消息<textarea
          v-model="message"
          placeholder="描述要在这个目录中完成的任务…"
        />
      </label>
      <p v-if="problem" class="error" role="alert">{{ problem }}</p>
      <div class="choices">
        <button type="button" @click="emit('close')">取消</button>
        <button class="primary" type="submit" :disabled="!valid || saving">
          <Send />{{ saving ? "正在创建…" : "创建并发送" }}
        </button>
      </div>
    </fieldset>
  </form>
</template>
<style scoped>
fieldset {
  border: 0;
  padding: 0;
  min-width: 0;
  margin: 0;
}
.host,
.roots button,
p {
  font-size: 12px;
  color: #59736c;
}
.host {
  margin: 0 0 16px;
}
input {
  margin-bottom: 8px;
}
.roots {
  max-height: min(150px, 26dvh);
  overflow: auto;
  margin-bottom: 14px;
}
.roots button {
  width: 100%;
  overflow-wrap: anywhere;
  gap: 10px;
}
.roots b {
  color: #192f2b;
  font-size: 13px;
}
.roots [aria-pressed="true"] {
  background: #e7f4ee;
  color: #155c51;
}
p.error {
  color: #983f21;
}
</style>
