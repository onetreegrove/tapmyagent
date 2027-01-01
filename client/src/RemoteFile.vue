<script setup lang="ts">
import { ref, computed, onMounted, onBeforeUnmount, shallowRef } from "vue";
import { Channel, invoke } from "@tauri-apps/api/core";
import { Download, ZoomIn, ZoomOut, Share2, X } from "lucide-vue-next";
import { downloadMessage, type DownloadReceipt, type PreviewTarget } from "./remote";
const props = defineProps<{ target: PreviewTarget; android: boolean }>();
const emit = defineEmits<{ close: []; revoke: [message: string] }>();
const file = shallowRef<{
  name: string;
  size: number;
  mime: string;
  data: string;
  digest: string;
}>();
const issue = ref(""),
  zoom = ref(1),
  sharing = ref(false);
const downloading = defineModel<boolean>("downloading", { required: true });
const message = ref("");
const downloadError = ref("");
let active = true;
onBeforeUnmount(() => (active = false));
function failure(e: unknown) {
  if (!active) return;
  const err = e as { kind?: string; message?: string };
  if (err?.kind === "revoked") emit("revoke", err.message ?? "授权已失效");
  else
    issue.value =
      err?.message || "无法读取文件，请检查网关能力、路径和项目范围";
}
onMounted(async () => {
  try {
    const { path, ...scope } = props.target;
    file.value = await invoke("project_read", {
      ...scope,
      request: { kind: "file", path },
    });
  } catch (e) {
    failure(e);
    if (props.android && (e as { kind?: string })?.kind === "other")
      issue.value = "无法预览，文件可能超过 8 MiB。可以尝试直接下载。";
  }
});
const text = computed(() => {
  if (file.value?.mime !== "text/plain") return;
  const raw = atob(file.value.data.slice(0, 256 * 1024));
  return new TextDecoder().decode(Uint8Array.from(raw, (c) => c.charCodeAt(0)));
});
async function download(choose = false) {
  if (downloading.value || sharing.value) return;
  downloading.value = true;
  downloadError.value = "";
  message.value = "正在连接网关…";
  const progress = new Channel<{ ready?: boolean; received: number; total: number }>();
  progress.onmessage = ({ ready, received, total }) => {
    if (!active || !downloading.value) return;
    message.value = ready
      ? choose ? "请选择保存位置" : "正在保存并校验文件…"
      : "正在下载 " + (total ? Math.floor(received * 100 / total) : 100) + "%";
  };
  try {
    const saved = await invoke<DownloadReceipt>("download_file", {
      request: { ...props.target, digest: file.value?.digest, choose },
      progress,
    });
    message.value = downloadMessage(saved);
  } catch (e) {
    message.value = "";
    const err = e as { kind?: string; message?: string };
    if (err.kind === "revoked") emit("revoke", err.message ?? "授权已失效");
    else downloadError.value = err.message || "下载失败，请重新打开文件";
  } finally {
    downloading.value = false;
  }
}
async function share() {
  if (!file.value || sharing.value) return;
  sharing.value = true;
  try {
    await invoke("share_file", { ...props.target, data: file.value.data });
  } catch (e) {
    failure(e);
  } finally {
    sharing.value = false;
  }
}
</script>
<template>
  <div class="heading" id="fileTitle">
    远程文件
    <button type="button" aria-label="关闭文件" :disabled="downloading" @click="emit('close')">
      <X />
    </button>
  </div>
  <p class="path">{{ target.path }}</p>
  <div v-if="android" class="toolbar">
    <button type="button" class="primary" :disabled="sharing || downloading" @click="download()">
      <Download />{{ downloading ? "下载中…" : "下载到手机" }}
    </button>
    <button type="button" :disabled="sharing || downloading" @click="download(true)">另存为</button>
    <small>最大 32 MiB</small>
  </div>
  <p v-if="message" class="path" role="status">{{ message }}</p>
  <p v-if="downloadError" class="error" role="alert">{{ downloadError }}</p>
  <p v-if="issue && !message && !downloadError" class="error" role="alert">{{ issue }}</p>
  <template v-if="file">
    <div class="toolbar">
      <small>{{ (file.size / 1024).toFixed(1) }} KiB</small>
      <template v-if="file.mime.startsWith('image/')">
        <button aria-label="缩小" :disabled="zoom <= 0.5" @click="zoom -= 0.5">
          <ZoomOut />
        </button>
        {{ zoom * 100 }}%
        <button aria-label="放大" :disabled="zoom >= 5" @click="zoom += 0.5">
          <ZoomIn />
        </button>
      </template>
      <button v-if="android" :disabled="sharing || downloading" @click="share">
        <Share2 />分享
      </button>
    </div>
    <template v-if="text !== undefined">
      <small v-if="file.size > 192 * 1024">仅展示前 192 KiB</small>
      <pre>{{ text }}</pre>
    </template>
    <div v-else-if="file.mime.startsWith('image/')" class="photo">
      <img
        :src="'data:' + file.mime + ';base64,' + file.data"
        :style="{ width: zoom * 100 + '%' }"
        :alt="file.name"
        @error="issue = '无法解码图片'"
      />
    </div>
    <p v-else>此格式不支持预览。打开文件前请确认来源可信。</p>
  </template>
  <p v-else-if="!issue">正在核对并读取文件…</p>
  <small>只读预览 · 最大 8 MiB</small>
</template>
<style scoped>
.path {
  overflow-wrap: anywhere;
  font-size: 14px;
  user-select: text;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  color: #175f54;
}
.toolbar small {
  margin-right: auto;
}
pre,
.photo {
  max-height: 55dvh;
  overflow: auto;
  overscroll-behavior: contain;
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  padding: 12px;
  border-radius: 10px;
  background: #17302b;
  color: white;
  user-select: text;
}
.photo img {
  max-width: none;
  display: block;
  margin: auto;
}
</style>
