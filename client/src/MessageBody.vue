<script setup lang="ts">
import { openRemote } from "./remote";
import { computed, h, provide } from "vue";
import { renderMessage } from "./markdown";
import CodeBlock from "./CodeBlock.vue";
import MessageLink from "./MessageLink.vue";
const props = defineProps<{
  text: string;
  openFile?: (path: string) => void;
}>();
provide(openRemote, () => props.openFile);
const content = computed(() =>
  renderMessage(props.text, CodeBlock, MessageLink),
);
const Body = () => h("div", { class: "markdown" }, content.value);
</script>
<template><Body /></template>
<style>
.markdown {
  white-space: normal;
  min-width: 0;
  line-height: 1.65;
}
.markdown p {
  white-space: pre-wrap;
  margin-block: 0.6em;
}
.markdown > :first-child {
  margin-top: 0;
}
.markdown > :last-child {
  margin-bottom: 0;
}
.markdown :is(h1, h2, h3, h4, h5, h6) {
  line-height: 1.35;
  margin: 1em 0 0.35em;
  font-weight: 650;
}
.markdown h1 {
  font-size: 1.4em;
}
.markdown h2 {
  font-size: 1.24em;
}
.markdown h3 {
  font-size: 1.1em;
}
.markdown :is(ul, ol) {
  padding-inline-start: 1.55em;
  margin: 0.4em 0;
}
.markdown li {
  margin: 0.18em 0;
}
.markdown blockquote {
  border-left: 3px solid #7eafa2;
  margin: 10px 0;
  padding: 1px 12px;
  color: #496661;
}
.markdown :not(pre) > code {
  font-size: 0.9em;
  background: #708f851c;
  padding: 2px 4px;
  border-radius: 4px;
  white-space: pre-wrap;
}
.markdown pre {
  white-space: pre;
}
/* Only horizontal gestures belong to code and tables. Let an upward
   swipe continue scrolling the conversation even on a narrow block. */
.markdown pre,
.markdown .message-table {
  max-width: 100%;
  overflow-x: auto;
  overflow-y: hidden;
  overscroll-behavior: contain auto;
}
.markdown table {
  border-collapse: collapse;
  font-size: 0.92em;
  min-width: 100%;
}
.markdown th,
.markdown td {
  padding: 6px 10px;
  min-width: 85px;
  max-width: 18em;
  border: 1px solid #d1dfdb;
}
.markdown th {
  background: #e3efeb;
}
.markdown li input {
  width: auto;
}
</style>
