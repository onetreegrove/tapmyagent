@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.components

import android.os.SystemClock
import androidx.compose.ui.platform.LocalContext
import com.tapmyagent.android.data.local.TaskPreferences
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.tapmyagent.android.domain.*
import com.tapmyagent.android.ui.theme.statusColors
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.delay

@Composable
internal fun TaskCenterEntry(
    recent: List<ThreadSummary>,
    attention: Map<String, ThreadAttentionState>,
    open: () -> Unit,
) {
    val waiting = remember(recent, attention) {
        recent.filter { it.activeFlags.isNotEmpty() }.map { it.id }.toSet()
            .plus(attention.filterValues { it.attention == ThreadAttention.NEEDS_INPUT }.keys).size
    }
    Surface(
        onClick = open, shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Rounded.List, null, Modifier.size(20.dp))
            Text("任务中心", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.titleSmall)
            if (waiting > 0) Text("$waiting 待处理", color = MaterialTheme.statusColors.warning,
                style = MaterialTheme.typography.labelMedium)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun TaskCenterSheet(
    server: ServerProfile,
    status: ConnectionStatus?,
    recent: List<ThreadSummary>,
    attention: Map<String, ThreadAttentionState>,
    load: suspend (String) -> List<ThreadSummary>,
    onReconnect: () -> Unit,
    onDismiss: () -> Unit,
    recoveryCount: () -> Long,
    others: List<ServerProfile>,
    serverAttention: (String) -> Map<String, ThreadAttentionState>,
    onOpen: (String, String, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember(context) { TaskPreferences(context) }
    var pins by remember(server.id) { mutableStateOf(preferences.pinned(server.id)) }
    var silenced by remember(server.id) { mutableStateOf(preferences.silenced(server.id)) }
    var muted by remember(server.id) { mutableStateOf(preferences.muted(server.id)) }
    var otherHosts by remember(server.id) { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var lastSuccess by remember(server.id) { mutableStateOf<Long?>(null) }
    var elapsed by remember(server.id) { mutableStateOf<Long?>(null) }
    var failure by remember(server.id) { mutableStateOf<UserFacingError?>(null) }
    var visible by remember { mutableStateOf(false) }
    val observed = remember(server.id, status, visible) { TaskObservation() }
    var minutes by remember(server.id, status, visible) { mutableStateOf(emptyMap<String, Long>()) }
    var snapshot by remember(server.id) { mutableStateOf<List<ThreadSummary>?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    LifecycleResumeEffect(server.id) {
        visible = true
        onPauseOrDispose { visible = false }
    }
    LaunchedEffect(server.id, visible, generation, status) {
        if (!visible || status !is ConnectionStatus.Connected) return@LaunchedEffect
        while (true) {
            loading = true
            try {
                val start = SystemClock.elapsedRealtime()
                runSuspendCatching { load(server.id) }
                    .onSuccess {
                        snapshot = it
                        failure = null
                        lastSuccess = System.currentTimeMillis()
                        elapsed = SystemClock.elapsedRealtime() - start
                        minutes = observed.update(taskGroups(it, serverAttention(server.id), pins), SystemClock.elapsedRealtime())
                    }
                    .onFailure {
                        observed.update(emptyMap(), 0L)
                        minutes = emptyMap()
                        failure = it.toUserFacingError("无法刷新任务")
                    }
            } finally {
                loading = false
            }
            delay(15_000)
        }
    }
    val groups = remember(snapshot, recent, attention, pins) {
        taskGroups(snapshot ?: recent, attention, pins)
    }
    val currentError = (status as? ConnectionStatus.Failed)?.error ?: failure
    val waiting = groups[TaskGroup.APPROVAL].orEmpty().size + groups[TaskGroup.INPUT].orEmpty().size
    val running = groups[TaskGroup.RUNNING].orEmpty().size
    if (otherHosts) AlertDialog(
        onDismissRequest = { otherHosts = false },
        title = { Text("其他在线服务器") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (others.isEmpty()) Text("暂无其他已连接的服务器")
                others.forEach { host ->
                    key(host.id) {
                        var tasks by remember { mutableStateOf<Map<TaskGroup, List<ThreadSummary>>?>(null) }
                        var failed by remember { mutableStateOf(false) }
                        LaunchedEffect(visible) {
                            if (!visible) return@LaunchedEffect
                            while (true) {
                                runSuspendCatching { load(host.id) }.onSuccess {
                                    tasks = taskGroups(it, serverAttention(host.id), preferences.pinned(host.id))
                                    failed = false
                                }.onFailure { failed = true }
                                delay(15_000)
                            }
                        }
                        Text(host.name, style = MaterialTheme.typography.titleMedium)
                        when {
                            failed -> Text("查询失败，请稍后重试")
                            tasks == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            tasks.isNullOrEmpty() -> Text("暂无待处理任务")
                            else -> tasks?.forEach { (group, threads) ->
                                threads.forEach { task ->
                                    Text(group.label + " · " + task.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            onOpen(host.id, task.id, group == TaskGroup.INPUT || group == TaskGroup.APPROVAL)
                                        }.padding(vertical = 14.dp))
                                }
                            }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { otherHosts = false }) { Text("返回") } },
    )
    if (showDiagnostics) AlertDialog(
        onDismissRequest = { showDiagnostics = false },
        title = { Text("连接诊断") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(server.name + " · " + (status ?: ConnectionStatus.Disconnected).label())
                Text(if (server.webSocketUrl.startsWith("wss:", true)) "加密连接 WSS" else "明文连接 WS")
                Text("最近成功刷新  " + (lastSuccess?.let {
                    java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(it))
                } ?: "暂无"))
                Text("上次任务查询耗时  " + (elapsed?.let { "$it ms" } ?: "暂无"))
                Text("本次打开应用后自动重试  " + recoveryCount() + " 次")
                currentError?.let {
                    Text(it.summary, color = MaterialTheme.colorScheme.error)
                    Text(diagnosticHint(it))
                }
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("此服务器静音", Modifier.weight(1f))
                    Switch(checked = muted, onCheckedChange = { muted = it; preferences.mute(server.id, null, it) })
                }
                if (silenced.isNotEmpty()) {
                    TextButton(onClick = {
                        silenced.forEach { preferences.mute(server.id, it, false) }
                        silenced = emptySet()
                    }) { Text("解除 " + silenced.size + " 个会话的静音") }
                }
                val manager = androidx.core.app.NotificationManagerCompat.from(context)
                Text(if (manager.areNotificationsEnabled()) "系统通知已开启，可按类型调整提醒。" else "系统通知已关闭，无法接收后台提醒。")
                TextButton(onClick = {
                    val intent = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                    if (intent.resolveActivity(context.packageManager) != null) context.startActivity(intent)
                    else context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:" + context.packageName)))
                }) { Text("系统通知设置") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                showDiagnostics = false
                if (status is ConnectionStatus.Connected) generation++ else onReconnect()
            }, enabled = status !is ConnectionStatus.Connecting) {
                Text(if (status is ConnectionStatus.Connected) "重新检测" else "重新连接")
            }
        },
        dismissButton = { TextButton(onClick = { showDiagnostics = false }) { Text("关闭") } },
    )
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.82f).navigationBarsPadding()) {
            Row(Modifier.padding(start = 22.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("任务中心", style = MaterialTheme.typography.headlineSmall)
                    Text(server.name, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { showDiagnostics = true }) { Text(if (muted) "诊断 · 静音" else "连接诊断") }
                if (status is ConnectionStatus.Connected) {
                    IconButton(onClick = { generation++ }, enabled = !loading) {
                        Icon(Icons.Rounded.Refresh, "刷新任务")
                    }
                } else TextButton(onClick = onReconnect, enabled = status !is ConnectionStatus.Connecting) {
                    Text(if (status is ConnectionStatus.Connecting) "连接中…" else "重连")
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("待处理 $waiting    运行中 $running    失败 " + groups[TaskGroup.FAILED].orEmpty().size +
                "    待查看 " + groups[TaskGroup.READY].orEmpty().size, modifier = Modifier.padding(start = 22.dp, bottom = 10.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (others.isNotEmpty()) TextButton(onClick = { otherHosts = true }, modifier = Modifier.padding(start = 12.dp)) {
                Text("查看其他在线服务器 · " + others.size)
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
            val hint = when {
                status !is ConnectionStatus.Connected -> "当前离线，任务状态可能已变化"
                failure != null -> failure?.summary + " · 以下为上次可用的记录"
                else -> null
            }
            if (hint != null) Text(hint, Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.statusColors.warning)
            if (groups.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(when {
                        loading -> "正在查找任务…"
                        hint != null -> "暂无可用记录"
                        else -> "当前服务器没有待处理的任务"
                    }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
                groups.forEach { (group, threads) ->
                    item("heading:$group") {
                        Text(group.label + "  " + threads.size, Modifier.padding(start = 22.dp, top = 20.dp, bottom = 6.dp),
                            style = MaterialTheme.typography.titleSmall, color = when (group) {
                                TaskGroup.APPROVAL, TaskGroup.INPUT -> MaterialTheme.statusColors.warning
                                TaskGroup.FAILED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            })
                    }
                    items(threads, key = { "task:" + it.id }) { thread ->
                        val pinned = thread.id in pins
                        val pending = group == TaskGroup.APPROVAL || group == TaskGroup.INPUT
                        var menu by remember { mutableStateOf(false) }
                        val quiet = thread.id in silenced
                        Row(Modifier.fillMaxWidth().clickable { onOpen(server.id, thread.id, pending) }
                            .padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text((if (pinned) "置顶 · " else "") + (if (quiet) "静音 · " else "") + thread.title, style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                thread.taskDetail?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
                                }
                                val duration = minutes[thread.id]?.takeIf { it > 0 && failure == null &&
                                    status is ConnectionStatus.Connected && (pending || group == TaskGroup.RUNNING) }
                                Text(projectName(thread.cwd) + " · " + (duration?.let {
                                    if (pending) "已观察到等待 $it 分钟" else "已观察到运行 $it 分钟"
                                } ?: relativeTime(thread.recencyAt ?: thread.updatedAt)),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Box {
                                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "任务操作") }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(text = { Text(if (pinned) "取消置顶" else "组内置顶") }, onClick = {
                                        pins = if (pinned) pins - thread.id else pins + thread.id
                                        preferences.pin(server.id, pins)
                                        menu = false
                                    })
                                    DropdownMenuItem(text = { Text(if (quiet) "恢复会话提醒" else "此会话静音") }, onClick = {
                                        preferences.mute(server.id, thread.id, !quiet)
                                        silenced = preferences.silenced(server.id)
                                        menu = false
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
