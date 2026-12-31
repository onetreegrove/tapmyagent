<script setup lang="ts">
import { computed } from "vue";
import { windowName, dateTime, type Quota, type Usage } from "./account";
const props = defineProps<{
  quota?: Quota;
  usage?: Usage;
  desktop?: boolean;
}>();
const max = computed(() =>
  Math.max(1, ...(props.usage?.days.map((d) => d.tokens) ?? [])),
);
</script>
<template>
  <section v-if="quota">
    <strong>{{ desktop ? "AGY 模型组额度" : "Codex 账号额度" }}</strong>
    <p v-if="quota.updated">更新于 {{ dateTime(quota.updated) }}</p>
    <div v-for="(g, i) in quota.groups" :key="i" class="group">
      <b>{{ g.name }}</b>
      <div v-for="(w, k) in g.windows" :key="k">
        {{ windowName(w.minutes) }} · 已用 {{ w.used }}%
        <progress :value="w.used" max="100" />
        <small>重置时间 {{ dateTime(w.reset) }}</small>
      </div>
      <p v-if="!g.windows.length">没有窗口数据</p>
      <p v-if="g.unlimited || g.balance">
        点数 · {{ g.unlimited ? "不限" : g.balance }}
      </p>
      <p v-if="g.remaining != null">个人限额剩余 {{ g.remaining }}%</p>
    </div>
    <p v-if="quota.resets != null">可用重置次数 {{ quota.resets }}</p>
  </section>
  <section v-if="usage">
    <strong
      >{{ desktop ? "这台 Mac 的 AGY 历史估算" : "Codex 账号每日用量" }} ·
      Token</strong
    >
    <p v-if="desktop">
      按 Mac 本地日期统计最近 30 天的可读历史，与账号额度分开计算。
    </p>
    <p v-if="usage.partial">部分记录缺失或超过展示上限</p>
    <p v-if="usage.total != null">累计 {{ usage.total.toLocaleString() }}</p>
    <p v-if="!usage.days.length">没有每日数据</p>
    <div class="days">
      <div v-for="d in usage.days" :key="d.date">
        <time>{{ d.date }}</time><span
          ><i :style="{ width: (100 * d.tokens) / max + '%' }" /></span
        ><b>{{ d.tokens.toLocaleString() }}</b>
      </div>
    </div>
  </section>
</template>
<style scoped>
section {
  margin: 14px 0;
  overflow-wrap: anywhere;
}
.group {
  padding: 12px;
  background: #f2f6f5;
  border-radius: 10px;
  margin: 10px 0;
}
.group div {
  margin-top: 8px;
}
progress {
  display: block;
  width: 100%;
  accent-color: #155c51;
}
.days {
  max-height: 220px;
  overflow: auto;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
.days div {
  display: flex;
  gap: 8px;
  align-items: center;
  margin: 8px 0;
}
.days span {
  flex: 1;
  background: #e3eae7;
}
.days i {
  display: block;
  height: 10px;
  background: #237463;
}
</style>
