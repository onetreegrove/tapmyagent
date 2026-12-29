package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tapmyagent.android.domain.ConversationItem
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.DesktopMessage
import com.tapmyagent.android.domain.desktopTaskRunning
import com.tapmyagent.android.domain.publicText
import com.tapmyagent.android.util.runSuspendCatching
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

internal val ConversationState.desktopDetailsLabel: String
    get() = if (desktopTaskRunning) "任务详情 · 运行中" else "任务详情"

internal fun ConversationState.desktopInputHint(messages: List<DesktopMessage>): String = when {
    desktopTaskRunning -> "发送后排队，空闲时自动提交"
    isRunning -> "等待桌面同步，发送后排队"
    messages.any { !it.delivered } -> "发送后按队列顺序提交"
    else -> "向 Antigravity 发送消息"
}

@Composable
internal fun DesktopBar(conversation: ConversationState, legacy: Boolean, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(when {
            legacy -> "正在自动确认上次发送"
            conversation.desktopTaskRunning -> "桌面运行中 · 新消息将排队"
            conversation.isRunning -> "等待桌面同步"
            conversation.inputRevision != null -> "可续聊"
            else -> "桌面记录"
        }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = open) { Text("任务详情") }
    }
}

@Composable
internal fun DesktopQueue(vm: ChatViewModel, conversation: ConversationState, messages: List<DesktopMessage>) {
    val warning by vm.outbox.warning.collectAsStateWithLifecycle()
    val lastUser = conversation.items.lastOrNull { it is ConversationItem.UserMessage }
    val visible = messages.filterNot {
        it.delivered || (it.started && it.error == null && lastUser?.publicText()?.trim() == it.text &&
            lastUser.id != it.priorUser)
    }
    if (warning != null) Text(warning.orEmpty(), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
    if (visible.isEmpty()) return
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 144.dp).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.End) {
        items(visible, key = { it.id }) { item ->
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                    Text(item.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item.error ?: if (item.started) "发送中" else "本地排队",
                            Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall,
                            color = if (item.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        if (!item.started || item.error != null) {
                            TextButton({ vm.withdrawDesktop(item, true) }) { Text("移回输入框") }
                            TextButton({ vm.withdrawDesktop(item, false) }) { Text("移除") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DesktopModelDialog(selected: String?, close: () -> Unit, choose: (String?) -> Unit) {
    var model by remember { mutableStateOf(selected.orEmpty()) }
    AlertDialog(onDismissRequest = close, title = { Text("下一轮模型") }, text = {
        Column {
            listOf("" to "桌面默认", "flash_lite" to "Flash Lite", "flash" to "Flash", "pro" to "Pro").forEach { (id,label) ->
                Row(Modifier.fillMaxWidth().clickable { model = id }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(model == id, { model = id })
                    Text(label)
                }
            }
            OutlinedTextField(model, { model = it }, label = { Text("模型 ID") }, singleLine = true)
            Text("实际使用的模型以桌面回报为准。", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        TextButton({ choose(model.ifBlank { null }) }, enabled = model.isBlank() ||
            model.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))) { Text("应用") }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
internal fun DesktopDetails(vm: ChatViewModel, automations: Boolean, live: Boolean, close: () -> Unit, thread: (String) -> Unit, file: (String) -> Unit) {
    var section by remember { mutableStateOf("steps") }
    var attempt by remember { mutableIntStateOf(0) }
    var query by remember(section) { mutableStateOf("") }
    var rows by remember(section, attempt, query) { mutableStateOf<List<JsonObject>?>(null) }
    var failed by remember(section, attempt, query) { mutableStateOf(false) }
    val tabs = listOfNotNull("steps" to "执行过程", "remote" to "官方远控",
        if (live) "events" to "实时事件" else null,
        if (automations) "automations" to "自动化" else null, "changes" to "变更", "files" to "项目文件", "artifacts" to "产物", "agents" to "子代理",
        "stats" to "统计", "resources" to "技能与扩展")
    LaunchedEffect(vm, section, attempt, query) {
        if (section == "remote") return@LaunchedEffect
        if (section == "files") delay(250)
        do {
            runSuspendCatching { vm.details(section, query.trim()) }.onSuccess { rows = it }.onFailure { failed = true }
            if (failed || section in listOf("resources", "files") || (section != "automations" && vm.state.value.conversation?.isRunning != true)) break
            delay(3000)
        } while (true)
    }
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.78f).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("任务详情", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (section != "remote") TextButton({ attempt++ }) { Text("刷新") }
                    TextButton(close) { Text("关闭") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    tabs.forEach { (id,title) -> FilterChip(section == id, { section = id }, { Text(title) }) }
                }
                if (section == "remote") {
                    DesktopRemote()
                    return@Column
                }
                if (section == "files") OutlinedTextField(query, { query = it.take(128) }, Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text("搜索文件名或路径") })
                Text(when (section) {
                    "files" -> "在当前项目中搜索，点按文件预览或保存。"
                    "changes" -> "最近的成功写入，按文件合并。点按查看当前内容。"
                    "steps" -> "最近 500 个工具或错误步骤，最新在前。"
                    "stats" -> "基于最近 2000 条可识别生成记录估算，不代表账单。"
                    "events" -> "当前会话与子代理最近 30 分钟内的 Hook 事件，最多 60 条。需在 Mac 启用原生 Hook。"
                    "automations" -> "本机定时 Sidecar 及各自最近 5 条会话。点按查看记录，启停和权限请在 AGY 管理。"
                    "resources" -> "只读目录与配置，未检测服务在线状态。"
                    "agents" -> "关联会话仅供查看。"
                    else -> "点按文件可预览或保存。"
                }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                when {
                    failed -> Text("读取失败，请刷新重试")
                    rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    section == "files" && query.isBlank() -> Unit
                    rows.isNullOrEmpty() -> Text("暂无记录")
                    else -> key(section) {
                        LazyColumn(Modifier.weight(1f)) {
                            items(rows.orEmpty()) { entry ->
                                val path = entry["path"]?.jsonPrimitive?.content
                                val target = entry["thread"]?.jsonPrimitive?.content
                                val detail = entry["detail"]?.jsonPrimitive?.content.orEmpty()
                                val link = path != null || target != null
                                Column(Modifier.fillMaxWidth().clickable(enabled = link) {
                                    if (path != null) file(path) else if (target != null) thread(target)
                                }.padding(vertical = 10.dp)) {
                                    Text(entry.getValue("title").jsonPrimitive.content,
                                        color = if (link) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        style = MaterialTheme.typography.titleSmall)
                                    if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall)
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}
