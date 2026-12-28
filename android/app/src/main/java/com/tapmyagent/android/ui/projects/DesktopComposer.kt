package com.tapmyagent.android.ui.projects

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopComposer(
    message: String, online: Boolean, pending: Boolean, sending: Boolean,
    revision: String?, draftRevision: String?,
    onChange: (String) -> Unit, onSubmit: (String?) -> Unit,
) {
    var confirm by remember(message, revision, pending) { mutableStateOf(false) }
    if (confirm && revision != null && !pending) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("会话已更新") },
            text = { Text("这份草稿基于较早的会话。请核对最新回复，再决定是否继续发送。") },
            confirmButton = {
                TextButton(enabled = online && !sending, onClick = { confirm = false; onSubmit(revision) }) {
                    Text("已核对，继续发送")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("返回查看") } },
        )
    }
    val tooLong = message.trim().toByteArray().size > 8192
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            when {
                sending -> "正在核对原会话…"
                pending -> "结果待核对 · 只查询上次发送，不会重发"
                !online -> "重新同步后可发送，草稿已保留"
                tooLong -> "消息超过 8192 字节，请缩短内容"
                else -> "在原会话中续聊"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (tooLong && !pending) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = message, onValueChange = onChange, modifier = Modifier.weight(1f),
                placeholder = { Text("发送消息") },
                maxLines = 5, readOnly = sending || pending, shape = MaterialTheme.shapes.large,
            )
            Button(
                onClick = {
                    if (!pending && draftRevision != revision) confirm = true
                    else onSubmit(null)
                },
                enabled = online && !sending && (pending || (revision != null && message.isNotBlank() && !tooLong)),
            ) {
                Text(if (pending) "核对" else "发送")
            }
        }
    }
}
