<script setup lang="ts">
import { ref } from "vue";
import { Paperclip, X } from "lucide-vue-next";
import { accept, prepare, type Attachment } from "./attachments";
const props = defineProps<{ files: Attachment[]; disabled: boolean }>();
const emit = defineEmits<{
  update: [files: Attachment[]];
  loading: [busy: boolean];
}>();
const picker = ref<HTMLInputElement>(),
  problem = ref(""),
  loading = ref(false);
async function choose() {
  const el = picker.value;
  if (!el?.files?.length || props.disabled || loading.value) return;
  const files = Array.from(el.files);
  el.value = "";
  problem.value = "";
  loading.value = true;
  emit("loading", true);
  try {
    const next = await prepare(props.files, files);
    if (picker.value) emit("update", next);
  } catch (e) {
    problem.value = e instanceof Error ? e.message : "读取失败";
  } finally {
    loading.value = false;
    if (picker.value) emit("loading", false);
  }
}
</script>
<template>
  <div class="attachments">
    <input
      ref="picker"
      type="file"
      multiple
      hidden
      :accept="accept"
      @change="choose"
    />
    <button
      type="button"
      class="pick"
      :disabled="disabled || loading"
      @click="picker?.click()"
    >
      <Paperclip />{{ loading ? "正在读取…" : "添加图片或音频"
      }}<small>单个 16 MiB · 最多 8 个</small>
    </button>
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
          {{ file.name
          }}<button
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
.pick {
  color: #156550;
  gap: 6px;
  min-height: 34px;
  padding: 0;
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
