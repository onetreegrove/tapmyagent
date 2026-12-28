package com.tapmyagent.android.ui.agy

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.DesktopCatalog

@Composable
internal fun DesktopProjects(
    modifier: Modifier, catalog: DesktopCatalog?, connected: Boolean, failed: Boolean,
    refresh: () -> Unit, open: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf<String?>(null) }
    val groups = catalog?.projects.orEmpty()
    val rows = groups.mapNotNull { group ->
        if (query.isBlank() || group.name.contains(query, true)) group
        else group.copy(threads = group.threads.filter { it.title.contains(query, true) }).takeIf { it.threads.isNotEmpty() }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("桌面项目", style = MaterialTheme.typography.titleLarge)
                    Text(when {
                        !connected -> "连接已断开 · 数据可能过期"
                        failed -> "无法读取项目，请检查 Mac 上的 AGY 版本"
                        catalog == null -> "正在同步…"
                        else -> (if (catalog.online) "在线" else "桌面离线 · 本机历史") +
                            " · " + groups.size + " 个项目 · " + groups.sumOf { it.threads.size } + " 条会话"
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = refresh) { Text(if (connected) "刷新" else "重连") }
            }
            OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), placeholder = { Text("搜索项目或会话标题") })
        }
        if (rows.isEmpty() && catalog != null) item { Text("没有匹配的项目或会话") }
        rows.forEach { group ->
            val shown = query.isNotBlank() || expanded == group.path
            item(key = group.path) {
                Card(modifier = Modifier.fillMaxWidth().clickable {
                    expanded = if (shown) null else group.path
                }) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(group.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            Text(group.threads.size.toString() + if (shown) "  ▾" else "  ›")
                        }
                        if (group.folders.isNotEmpty()) Text(group.folders.joinToString(" · "),
                            maxLines = if (shown) 5 else 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (shown && group.threads.isEmpty()) Text("此项目暂无已索引的桌面会话")
                    }
                }
            }
            if (shown) items(group.threads, key = { it.id }) { thread ->
                Text(thread.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = connected && !failed) { open(thread.id) }
                        .padding(horizontal = 16.dp, vertical = 12.dp))
            }
        }
    }
}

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
            text = { Text("这份草稿基于较早的会话。请核对 Mac 最新回复，再决定是否继续发送。") },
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
                sending -> "正在核对 Mac 原会话…"
                pending -> "结果待核对 · 只查询上次发送，不会重发"
                !online -> "重新同步后可发送，草稿已保留"
                tooLong -> "消息超过 8192 字节，请缩短内容"
                else -> "在 Mac 原会话续聊 · 审批请在桌面处理"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (tooLong && !pending) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = message, onValueChange = onChange, modifier = Modifier.weight(1f),
                placeholder = { Text("向 Antigravity 发送消息") },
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
