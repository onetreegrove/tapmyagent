<script setup lang="ts">
import {
  computed,
  shallowRef,
  ref,
  watch,
  onBeforeUnmount,
  nextTick,
  reactive,
} from "vue";
import {
  Archive,
  ChevronRight,
  Ellipsis,
  Folder,
  RefreshCw,
  Search,
  SquarePen,
  X,
  SearchCode,
} from "lucide-vue-next";
import {
  directory,
  groupThreads,
  project,
  title,
  type Directory,
} from "./directory";
import type { Thread } from "./demo";
const props = defineProps<{
  rows: Thread[];
  origins?: ReadonlyMap<string, { parent: string } | null>;
  selected?: Thread;
  profile: string;
  engine: string;
  busy: boolean;
  more: boolean;
  canCreate: boolean;
  pending: boolean;
  canArchive: boolean;
  canManage: boolean;
  canSearch: boolean;
  drawer: boolean;
  revision: number;
}>();
const emit = defineEmits<{
  open: [thread: Thread];
  manage: [thread: Thread];
  create: [];
  more: [];
  revoked: [message: string];
  advanced: [];
}>();
const query = defineModel<string>("query", { required: true });
const archived = defineModel<boolean>("archived", { required: true });
const grouped = ref(false);
const catalog = shallowRef<Directory>();
const nav = ref<HTMLElement>();
const loading = ref(false),
  problem = ref("");
const needsIndex = computed(
  () =>
    !!props.profile &&
    (grouped.value || archived.value || !!query.value.trim()),
);
let generation = 0;
onBeforeUnmount(() => generation++);
async function refresh() {
  const run = ++generation;
  catalog.value = undefined;
  problem.value = "";
  loading.value = needsIndex.value;
  if (!needsIndex.value) return;
  try {
    const data = await directory(props.profile, props.engine, archived.value);
    if (run === generation) catalog.value = data;
  } catch (e) {
    if (run !== generation) return;
    const failure = e as { kind?: string; message?: string };
    if (failure?.kind === "revoked")
      emit("revoked", failure.message ?? "授权已失效");
    else
      problem.value = archived.value
        ? "无法读取归档"
        : "目录未加载，仅显示已读取会话";
  } finally {
    if (run === generation) loading.value = false;
  }
}
watch([needsIndex, archived, () => props.revision], refresh, {
  immediate: true,
});
const groups = computed(() =>
  groupThreads(
    catalog.value ?? { data: archived.value ? [] : props.rows, projects: [] },
    query.value,
    grouped.value,
  ),
);
const total = computed(() =>
  groups.value.reduce((sum, g) => sum + g.rows.length, 0),
);
const expanded = reactive(new Map<string, boolean>());
const limits = reactive(new Map<string, number>());
const focus = computed(() =>
  archived.value === !!props.selected?.archived
    ? props.selected?.id
    : undefined,
);
function opened(key: string) {
  return (
    !grouped.value ||
    (expanded.get(key) ??
      (!!query.value.trim() || groups.value[0]?.key === key))
  );
}
function limit(key: string) {
  return limits.get(key) ?? 50;
}
async function locate() {
  const id = focus.value;
  if (!id) return;
  for (const g of groups.value) {
    const pos = g.rows.findIndex((t) => t.id === id);
    if (pos < 0) continue;
    expanded.set(g.key, true);
    if (pos >= limit(g.key)) limits.set(g.key, Math.ceil((pos + 1) / 50) * 50);
    await nextTick();
    nav.value?.querySelector(".chosen")?.scrollIntoView({ block: "nearest" });
    break;
  }
}
watch([archived, grouped, query], () => {
  expanded.clear();
  limits.clear();
  if (nav.value) nav.value.scrollTop = 0;
});
watch(
  [
    focus,
    catalog,
    grouped,
    archived,
    () => !query.value.trim(),
    () => props.drawer,
    () => props.revision,
  ],
  locate,
  { flush: "post", immediate: true },
);
function finishSearch(e: KeyboardEvent) {
  if (!e.isComposing) (e.target as HTMLInputElement).blur();
}
</script>
<template>
  <div class="search">
    <Search /><input
      v-model="query"
      type="search"
      enterkeyhint="search"
      @keydown.enter="finishSearch"
      :placeholder="archived ? '搜索已归档会话' : '搜索会话或项目'"
      aria-label="搜索会话或项目"
    />
    <button v-if="query" aria-label="清空搜索" @click="query = ''">
      <X />
    </button>
    <button
      v-if="canSearch"
      :disabled="busy"
      title="跨引擎与正文搜索"
      aria-label="跨引擎与正文搜索"
      @click="emit('advanced')"
    >
      <SearchCode />
    </button>
  </div>
  <div class="caption tools">
    <button
      :aria-pressed="grouped"
      :disabled="busy"
      @click="grouped = !grouped"
    >
      <Folder />项目
    </button>
    <button
      v-if="canArchive"
      :aria-pressed="archived"
      :disabled="busy"
      @click="
        archived = !archived;
        query = '';
      "
    >
      <Archive />归档
    </button>
    <button
      v-if="canCreate && !archived"
      class="new-thread"
      :disabled="busy || pending"
      @click="emit('create')"
    >
      <SquarePen />新建会话
    </button>
  </div>
  <slot />
  <div class="summary">
    {{ archived ? "已归档" : grouped ? "项目分组" : "最近会话" }} · {{ total
    }}{{ more && !catalog && !archived ? "+" : "" }}
    <button
      v-if="needsIndex"
      :disabled="loading || busy"
      @click="refresh"
      aria-label="刷新目录"
    >
      <RefreshCw :class="{ spin: loading }" />
    </button>
  </div>
  <div v-if="problem" class="error" role="alert">
    {{ problem }}<button @click="refresh">重试</button>
  </div>
  <nav ref="nav" :aria-busy="loading">
    <template v-for="group in groups" :key="group.key">
      <button
        v-if="grouped"
        class="group"
        :aria-expanded="opened(group.key)"
        :title="group.path"
        @click="expanded.set(group.key, !opened(group.key))"
      >
        <ChevronRight />
        <div>
          <strong>{{ group.name }}</strong><span v-if="group.path">{{
            group.path
          }}</span>
        </div>
        {{ group.rows.length }}
      </button>
      <template v-if="opened(group.key)">
        <div
          class="row"
          :class="{ chosen: t.id === focus, nested: grouped }"
          v-for="t in group.rows.slice(0, limit(group.key))"
          :key="t.id"
        >
          <button
            class="read"
            :disabled="busy"
            :aria-current="t.id === focus ? 'true' : undefined"
            @click="emit('open', t)"
          >
            <strong
              >{{ t.forkedFromId || origins?.get(t.id) ? "分支 · " : ""
              }}{{ title(t) }}</strong
            ><span v-if="!grouped"><Folder />{{ project(t) }}</span>
          </button>
          <button
            v-if="canManage"
            class="options"
            :disabled="busy"
            :aria-label="'管理会话 ' + title(t)"
            @click="emit('manage', t)"
          >
            <Ellipsis />
          </button>
        </div>
        <button
          class="more"
          v-if="group.rows.length > limit(group.key)"
          @click="limits.set(group.key, limit(group.key) + 50)"
        >
          加载更多 · 剩余 {{ group.rows.length - limit(group.key) }} 条
        </button>
      </template>
    </template>
    <button
      v-if="
        !archived &&
        !catalog &&
        more &&
        !loading &&
        (!groups.length || grouped || total <= limit('all'))
      "
      class="more"
      :disabled="busy"
      @click="
        limits.set('all', limit('all') + 50);
        emit('more');
      "
    >
      加载更多会话
    </button>
    <p v-if="!total && !busy && !problem">
      {{
        loading
          ? "正在读取目录…"
          : query
            ? "没有匹配的会话"
            : archived
              ? "暂无归档会话"
              : "暂无可读会话"
      }}
    </p>
  </nav>
</template>
<style scoped>
.search {
  margin-bottom: 6px;
}
.tools {
  padding: 2px 0;
  gap: 4px;
  justify-content: flex-start;
}
.tools button {
  gap: 4px;
  min-height: 38px;
  padding: 6px 8px;
}
.tools button[aria-pressed="true"] {
  background: #dceee6;
  color: #125746;
  font-weight: 600;
}
.new-thread {
  margin-left: auto;
}
.summary,
.row,
.group,
.options {
  display: flex;
  align-items: center;
}
.summary {
  font-size: 12px;
  color: #60756d;
  padding: 2px 8px;
  min-height: 34px;
  justify-content: space-between;
}
.summary svg {
  width: 14px;
  height: 14px;
}
.row {
  margin-bottom: 3px;
  border-radius: 10px;
}
.row button {
  margin: 0;
}
.read,
.group div {
  flex: 1;
  min-width: 0;
}
.read {
  padding: 10px;
  min-height: 44px;
}
.options {
  justify-content: center;
  width: 40px;
  min-height: 44px;
  padding: 0;
  color: #47695f;
}
.group {
  color: #155c51;
  font-size: 13px;
  padding: 9px 5px;
  margin: 2px 0;
}
.group[aria-expanded="true"] svg {
  transform: rotate(90deg);
}
.group span {
  direction: rtl;
  text-align: left;
  unicode-bidi: plaintext;
}
.nested {
  margin-left: 18px;
}
nav p {
  color: #667a72;
  font-size: 13px;
  text-align: center;
}
@container (max-height:500px) and (max-width:760px) {
  .summary {
    display: none;
  }
}
</style>
