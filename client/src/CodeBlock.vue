<script setup lang="ts">
import { ref, onBeforeUnmount } from "vue";
import { invoke, isTauri } from "@tauri-apps/api/core";
import { Copy, Check } from "lucide-vue-next";
const props = defineProps<{ text: string }>();
const copied = ref(-1),
  failed = ref(-1);
let timer: number;
async function copy(text: string, index: number) {
  try {
    if (isTauri() && /Android/i.test(navigator.userAgent))
      await invoke("copy_code", { text });
    else if (navigator.clipboard?.writeText)
      await navigator.clipboard.writeText(text);
    else {
      const field = document.createElement("textarea");
      field.className = "copy-source";
      field.readOnly = true;
      field.value = text;
      document.body.append(field);
      try {
        field.select();
        if (!document.execCommand("copy")) throw Error();
      } finally {
        field.remove();
      }
    }
    copied.value = index;
    failed.value = -1;
  } catch {
    failed.value = index;
    copied.value = -1;
  }
  window.clearTimeout(timer);
  timer = window.setTimeout(() => {
    copied.value = failed.value = -1;
  }, 2200);
}
onBeforeUnmount(() => window.clearTimeout(timer));
</script>
<template>
  <div class="code-block">
    <button
      type="button"
      class="copy"
      @click="copy(props.text, 0)"
      aria-live="polite"
    >
      <Check v-if="copied === 0" /><Copy v-else />{{
        copied === 0 ? "已复制" : failed === 0 ? "请长按选择" : "复制代码"
      }}
    </button>
    <pre><code>{{text}}</code></pre>
  </div>
</template>
