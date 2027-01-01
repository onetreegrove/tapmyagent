<script setup lang="ts">
import { openRemote, remotePath } from "./remote";
import { ref, computed, watch, inject } from "vue";
import { webUrl, dataImage } from "./markdown";
import { invoke, isTauri } from "@tauri-apps/api/core";
const props = defineProps<{ href: string; label: string; image: boolean }>();
const open = inject(openRemote);
const android = isTauri() && /Android/i.test(navigator.userAgent);
const path = computed(() => remotePath(props.href));
const url = computed(() => webUrl(props.href));
const loaded = ref(""),
  problem = ref(""),
  expanded = ref(false);
const inline = computed(() => props.image && dataImage(props.href));
const source = computed(() => (inline.value ? props.href : loaded.value));
watch(
  () => props.href,
  () => {
    loaded.value = problem.value = "";
    expanded.value = false;
  },
);
async function visit() {
  const u = url.value;
  if (!u) return;
  if (!window.confirm("在浏览器打开此网页？\n" + u.href)) return;
  if (!isTauri()) {
    window.open(u.href, "_blank", "noopener,noreferrer");
    return;
  }
  try {
    await invoke("open_web", { href: u.href });
  } catch {
    problem.value = "请复制网址到浏览器打开";
    expanded.value = true;
  }
}
</script>
<template>
  <span class="message-link">
    <template v-if="image && (inline || url?.protocol === 'https:')">
      <button type="button" v-if="!source" @click="loaded = url!.href">
        加载图片 · {{ label }}（{{ url?.host }}）
      </button>
      <img
        v-else-if="!problem"
        :src="source"
        :alt="label"
        referrerpolicy="no-referrer"
        @error="problem = '图片无法加载'"
      />
    </template>
    <button type="button" v-else-if="url" @click="visit" :title="url.href">
      {{ label || href }}
    </button>
    <button
      v-else-if="path && open?.()"
      type="button"
      :title="path"
      @click="open?.()?.(path)"
    >
      {{ label || path }} · {{ android ? "预览或下载" : "预览" }}
    </button>
    <span v-else
      >{{ label || "链接"
      }}{{
        href && href !== label ? "（" + href.slice(0, 256) + "）" : ""
      }}</span
    >
    <small v-if="problem">{{ problem }} {{ expanded ? href : "" }}</small>
  </span>
</template>
<style scoped>
button {
  display: inline;
  padding: 0;
  min-height: 0;
  font: inherit;
  color: #146d5a;
  text-decoration: underline;
  text-underline-offset: 3px;
  overflow-wrap: anywhere;
  text-align: start;
}
img {
  display: block;
  max-width: 100%;
  width: 380px;
  height: 210px;
  object-fit: contain;
  object-position: left center;
  border-radius: 8px;
}
small {
  color: #934720;
  user-select: text;
}
</style>
