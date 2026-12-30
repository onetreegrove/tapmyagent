<script setup lang="ts">
import { computed } from "vue";
import { literal } from "./project";
const props = defineProps<{ text: string }>();
// Group adjacent lines to limit DOM nodes. Keep every character visible for approvals.
const chunks = computed(() => {
  const raw = literal(props.text);
  const parts: { tone: string; body: string }[] = [];
  for (const line of raw.match(/[^\n]*\n|[^\n]+$/g) ?? []) {
    const tone = line.startsWith("+")
      ? "add"
      : line.startsWith("-")
        ? "del"
        : line.startsWith("@@")
          ? "hunk"
          : "";
    const last = parts.at(-1);
    if (last?.tone === tone) last.body += line;
    else parts.push({ tone, body: line });
    if (parts.length > 1500) return [{ tone: "", body: raw }];
  }
  return parts;
});
</script>
<template>
  <pre
    class="patch"
  ><code v-for="(part,i) in chunks" :key="i" :class="part.tone">{{part.body}}</code></pre>
</template>
<style scoped>
.patch {
  background: #f6f8fa;
  color: #273830;
  font:
    12px/1.6 ui-monospace,
    monospace;
  direction: ltr;
  unicode-bidi: isolate;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  tab-size: 3;
  padding: 0;
  border: 1px solid #e1e9e6;
  border-radius: 9px;
  text-align: left;
  margin: 8px 0;
  user-select: text;
}
code {
  display: block;
  padding: 0 8px;
  font: inherit;
}
.add {
  background: #dcfce7;
  color: #13572f;
}
.del {
  background: #ffe4e6;
  color: #8e1c31;
}
.hunk {
  background: #e0effe;
  color: #28587e;
}
</style>
