<script setup lang="ts">
import { ref, onMounted } from "vue";
import { invoke } from "@tauri-apps/api/core";
const props = defineProps<{ profile: string; busy: boolean }>();
type Settings = { enabled: boolean; preview: boolean; allowed: boolean };
const state = ref<Settings>(),
  problem = ref(""),
  saving = ref(false);
async function update(enabled?: boolean, preview = false) {
  if (saving.value) return;
  saving.value = true;
  problem.value = "";
  try {
    state.value = await invoke<Settings>("alert_settings", {
      profile: props.profile,
      enabled,
      preview,
    });
    if (enabled && !state.value.allowed)
      problem.value = "未获得通知权限，请在 Android 设置中允许本应用发送通知。";
  } catch {
    problem.value = "无法读取或保存通知设置。";
  } finally {
    saving.value = false;
  }
}
onMounted(() => update());
</script>
<template>
  <div class="alerts">
    <label
      ><input
        type="checkbox"
        :disabled="!state || saving || busy"
        :checked="state?.enabled"
        @change="update(!state?.enabled)"
      />后台任务提醒</label
    >
    <label v-if="state?.enabled"
      ><input
        type="checkbox"
        :disabled="saving || busy"
        :checked="state.preview"
        @change="update(true, !state.preview)"
      />预览引擎和任务状态</label
    >
    <small
      >开启后，跟踪任务期间显示常驻同步通知。可从任务列表暂停。锁屏隐藏详情，系统终止应用后无法接收新提醒。</small
    >
    <p class="error" v-if="problem" role="alert">{{ problem }}</p>
  </div>
</template>
<style scoped>
.alerts {
  margin: 12px 0;
}
label {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 42px;
}
input {
  width: 18px;
  height: 18px;
  accent-color: #155c51;
}
small {
  display: block;
  color: #576a66;
  line-height: 1.5;
}
</style>
