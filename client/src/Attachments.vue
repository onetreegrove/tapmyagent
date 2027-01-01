<script setup lang="ts">
import { ref } from "vue";
import { ImagePlus, FileAudio, Wrench, X } from "lucide-vue-next";
import { prepare, type Attachment } from "./attachments";
const props = defineProps<{
  files: Attachment[];
  disabled: boolean;
  expanded: boolean;
}>();
const emit = defineEmits<{
  update: [files: Attachment[]];
  loading: [busy: boolean];
  collapse: [];
  tools: [];
}>();
const pictures = ref<HTMLInputElement>(),
  audio = ref<HTMLInputElement>(),
  problem = ref(""),
  loading = ref(false);
async function choose(event: Event) {
  const el = event.target as HTMLInputElement;
  // The picker may return while foreground reads are in progress. This
  // component is keyed by pairing and chat, so only its own result can land.
  if (!el.files?.length || loading.value) return;
  const files = Array.from(el.files);
  el.value = "";
  problem.value = "";
  loading.value = true;
  emit("loading", true);
  emit("collapse");
  try {
    const next = await prepare(
      props.files,
      files,
      el === pictures.value ? "image" : "audio",
    );
    if (el.isConnected) emit("update", next);
  } catch (e) {
    problem.value = e instanceof Error ? e.message : "读取失败";
  } finally {
    loading.value = false;
    if (el.isConnected) emit("loading", false);
  }
}
</script>
<template>
  <div class="attachments">
    <input
      ref="pictures"
      type="file"
      multiple
      hidden
      accept="image/*"
      @change="choose"
    />
    <input
      ref="audio"
      type="file"
      multiple
      hidden
      accept="audio/*"
      @change="choose"
    />
    <div v-if="expanded" class="add-menu" role="group" aria-label="附件与工具">
      <button
        type="button"
        :disabled="disabled || loading"
        @click="pictures?.click()"
      >
        <ImagePlus />本地图片
      </button>
      <button
        type="button"
        :disabled="disabled || loading"
        @click="audio?.click()"
      >
        <FileAudio />音频
      </button>
      <button
        type="button"
        :disabled="disabled || loading"
        @click="emit('tools')"
      >
        <Wrench />输入工具
      </button>
      <small>单个附件最大 16 MiB · 最多 8 个</small>
    </div>
    <p v-if="loading" role="status">正在读取附件…</p>
    <p v-if="problem" class="error" role="alert">{{ problem }}</p>
    <div v-if="files.length" class="previews">
      <figure v-for="(file, i) in files" :key="i">
        <img
          v-if="file.type === 'image'"
          :src="file.url"
          :alt="file.name"
          @error="problem = '无法预览该图片，请移除并检查格式'"
        />
        <audio v-else controls preload="metadata" :src="file.url"></audio>
        <figcaption>
          <span>{{ file.name }}</span>
          <button
            type="button"
            :disabled="disabled || loading"
            :aria-label="'移除 ' + file.name"
            @click="
              problem = '';
              emit(
                'update',
                files.filter((_, n) => n !== i),
              );
            "
          >
            <X />
          </button>
        </figcaption>
      </figure>
    </div>
    <small v-if="files.length"
      >仅保留在内存。编码后合计最多 40 MiB，模型可能不支持所选格式。</small
    >
  </div>
</template>
<style scoped>
.attachments {
  padding: 0 14px;
  flex: none;
  max-height: 29dvh;
  overflow: auto;
  font-size: 13px;
}
.add-menu {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 6px;
  margin: 6px auto;
  max-width: 772px;
}
.add-menu button {
  background: #eef6f2;
  color: #155c51;
  min-height: 52px;
  justify-content: center;
  gap: 5px;
}
.add-menu small {
  grid-column: 1 / -1;
  text-align: center;
}
small {
  font-size: 11px;
  color: #5d7069;
}
.previews {
  display: flex;
  gap: 10px;
  overflow-x: auto;
}
figure {
  margin: 0;
  max-width: 260px;
  flex: none;
}
img {
  height: 72px;
  max-width: 150px;
  object-fit: contain;
  border-radius: 8px;
}
audio {
  max-width: 245px;
}
figcaption {
  display: flex;
  align-items: center;
  overflow-wrap: anywhere;
  justify-content: space-between;
}
figcaption button {
  flex: none;
}
</style>
