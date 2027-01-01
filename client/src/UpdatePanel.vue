<script setup lang="ts">
import { ref, onMounted } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { X } from "lucide-vue-next";

defineProps<{ blocked: boolean }>();
const emit = defineEmits<{ close: []; lock: [value: boolean] }>();
type Version = { version: string; code: number };
type Action = "status" | "check" | "install" | "settings";
const info = ref<Version & { enabled: boolean }>(),
  next = ref<Version & { notes: string }>(),
  pending = ref<Action>(),
  error = ref(""),
  message = ref(""),
  needsPermission = ref(false);

async function run(kind: Action) {
  if (pending.value) return;
  pending.value = kind;
  emit("lock", true);
  error.value = message.value = "";
  const request = <T,>() => invoke<T>("app_update", { action: { kind } });
  try {
    switch (kind) {
      case "status":
        info.value = await request<Version & { enabled: boolean }>();
        break;
      case "check":
        next.value = undefined;
        needsPermission.value = false;
        next.value =
          (await request<(Version & { notes: string }) | null>()) ?? undefined;
        if (!next.value) message.value = "最近的发布中没有适用的新版本。";
        break;
      case "settings":
        await request();
        message.value = "从设置返回后，请再次点「下载并验证」。";
        break;
      case "install": {
        const result = await request<{ permission: boolean }>();
        needsPermission.value = result.permission;
        if (result.permission)
          message.value = "请先允许此来源安装应用，再返回下载。";
        else {
          next.value = undefined;
          message.value = "已交给系统安装器，请在系统界面确认。";
        }
        break;
      }
    }
  } catch (e) {
    error.value = typeof e === "string" ? e : "更新失败，已保留原版本";
  } finally {
    pending.value = undefined;
    emit("lock", false);
  }
}
onMounted(() => void run("status"));
</script>
<template>
  <div class="heading" id="updates-title">
    版本与更新<button
      aria-label="关闭版本与更新"
      :disabled="!!pending"
      @click="emit('close')"
    >
      <X />
    </button>
  </div>
  <h3>Android 应用</h3>
  <p v-if="info">当前版本 {{ info.version }}（{{ info.code }}）</p>
  <template v-if="info?.enabled">
    <p>检查时通过手机网络访问 GitHub，使用系统网络设置。不会发送配对信息。</p>
    <button class="option" :disabled="!!pending" @click="run('check')">
      检查更新
    </button>
    <section v-if="next">
      <strong>发现新版本 {{ next.version }}（{{ next.code }}）</strong>
      <p class="notes">{{ next.notes }}</p>
      <p>安装会重启应用。请先核对待确认消息，保存草稿。临时配对会丢失。</p>
      <p v-if="blocked">请先暂停任务跟踪或等待当前操作结束。</p>
      <button
        v-if="needsPermission"
        class="option"
        :disabled="!!pending"
        @click="run('settings')"
      >
        打开安装来源设置
      </button>
      <button
        class="primary"
        :disabled="!!pending || blocked"
        @click="run('install')"
      >
        下载并验证
      </button>
    </section>
  </template>
  <p v-else-if="info">当前为预览包或演练包。在线更新仅适用于正式包。</p>
  <p v-if="pending" role="status">
    {{
      pending === "install"
        ? "正在下载并验证安装包…"
        : pending === "check"
          ? "正在检查更新签名…"
          : "处理中…"
    }}
  </p>
  <p v-if="message" role="status">{{ message }}</p>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <h3>Mac 网关</h3>
  <p>在安装了本分支更新命令的 Mac 终端检查版本。</p>
  <code>~/.local/bin/tapmyagent check-update</code>
  <p>确认没有运行中的任务和待确认消息后，执行升级。网关将短暂重启。</p>
  <code>~/.local/bin/tapmyagent update</code>
</template>
<style scoped>
h3 {
  margin: 1rem 0 0.5rem;
  font-size: 1rem;
}
code {
  display: block;
  font-size: 0.85rem;
  overflow-wrap: anywhere;
  padding: 0.6rem;
  background: #eef7f3;
  border-radius: 8px;
  user-select: text;
}
.notes {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
section {
  margin: 1rem 0;
}
</style>
