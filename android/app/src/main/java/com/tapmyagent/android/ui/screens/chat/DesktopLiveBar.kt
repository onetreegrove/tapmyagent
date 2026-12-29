package com.tapmyagent.android.ui.screens.chat

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.officialRemoteUrl

@Composable
internal fun DesktopLiveBar(state: ChatUiState, control: (String, Boolean) -> Unit) {
    val conversation = state.conversation ?: return
    val live = conversation.desktopLive ?: return
    val key = live.key
    // Keep the confirmation mounted during thread/changed refreshes. The
    // operation is valid only for the same conversation and live control key.
    val ready = state.connectionStatus is ConnectionStatus.Connected &&
        !conversation.needsSync && !state.isSendingDraft && !live.waiting
    var confirmStop by remember(conversation.serverId, conversation.threadId, key) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (live.waiting) "等候 AGY 回调 · 最多 45 秒" else live.label,
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = if (live.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (conversation.isRunning && key != null && !live.waiting) {
            TextButton(onClick = { control(key, false) }, enabled = ready && state.draft.message.isNotBlank()) {
                Text("本轮补充")
            }
            TextButton(onClick = { confirmStop = true }, enabled = ready) { Text("请求停止") }
        }
    }
    if (confirmStop && key != null && conversation.isRunning) {
        AlertDialog(onDismissRequest = { confirmStop = false },
            title = { Text("请求停止本轮？") },
            text = { Text("AGY 会在下一次模型调用前后处理。已经启动的命令可能继续运行，本地排队消息仍会保留。") },
            confirmButton = { TextButton({
                confirmStop = false
                control(key, true)
            }, enabled = ready) { Text("请求停止") } },
            dismissButton = { TextButton({ confirmStop = false }) { Text("取消") } })
    }
}

@Composable
internal fun DesktopRemote() {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    val url = officialRemoteUrl(input)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("在官方 AGY 中处理审批、发送附件或选择工作目录。请在 Mac 的 AGY 设置中启用 Remote Control，并使用同一 Google 账号。")
        Text("可直接打开控制台选择这台 Mac，或粘贴 AGY 生成的设备或会话链接。这里不会传递草稿或 TapMyAgent 配对信息。",
            style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(input, { input = it; failed = false }, Modifier.fillMaxWidth(),
            label = { Text("官方远控链接（可选）") }, singleLine = true, isError = url == null,
            visualTransformation = PasswordVisualTransformation())
        if (url == null) Text("只接受官方 HTTPS 的 /r/ 或 /remote/ 链接", color = MaterialTheme.colorScheme.error)
        if (failed) Text("无法打开，请检查浏览器或官方客户端", color = MaterialTheme.colorScheme.error)
        Button(onClick = {
            if (url != null) {
                failed = runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                }.isFailure
                if (!failed) input = ""
            }
        }, enabled = url != null) {
            Text(if (input.isBlank()) "打开官方控制台" else "打开官方远控链接")
        }
    }
}
