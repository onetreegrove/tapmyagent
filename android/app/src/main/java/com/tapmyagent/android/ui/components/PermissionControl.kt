@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.PermissionLabel
import com.tapmyagent.android.domain.PermissionMode
import com.tapmyagent.android.domain.PermissionPreferences
import com.tapmyagent.android.domain.PermissionSelection
import com.tapmyagent.android.util.runSuspendCatching
import kotlinx.coroutines.launch

@Composable
internal fun PermissionControl(
    serverName: String,
    selected: PermissionLabel,
    prefs: PermissionPreferences,
    current: PermissionLabel?,
    enabled: Boolean,
    running: Boolean,
    historyKey: Pair<String, String>? = null,
    apply: suspend (PermissionSelection) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val inherit = selected.mode == PermissionMode.INHERIT
    val shown = if ((inherit || running) && current != null) current else selected
    val heading = when {
        running -> "运行中"
        current == null -> "权限"
        inherit -> "当前权限"
        else -> "下次发送"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = { open = true },
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 8.dp),
            colors = ButtonDefaults.textButtonColors(
                contentColor = if (shown.danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) {
            Icon(if (shown.danger) Icons.Rounded.Warning else Icons.Rounded.Lock, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("$heading · " + shown.text, style = MaterialTheme.typography.labelMedium)
            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
        }
        if (prefs.remembered != PermissionMode.INHERIT && prefs.remembered == selected.mode && !running) {
            Text("已记住", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
    if (!open) return
    val context = androidx.compose.ui.platform.LocalContext.current
    var showHistory by remember(historyKey) { mutableStateOf(false) }
    if (showHistory && historyKey != null) {
        val entries = remember(historyKey) {
            com.tapmyagent.android.data.local.TaskPreferences(context).history(historyKey.first, historyKey.second)
        }
        AlertDialog(
            onDismissRequest = { showHistory = false },
            title = { Text("本机审批记录") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("仅列出本机在此会话中最近提交的 20 条审批决定。服务端执行结果以会话为准。",
                        style = MaterialTheme.typography.bodySmall)
                    if (entries.isEmpty()) Text("暂无记录")
                    entries.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            },
            confirmButton = { TextButton(onClick = { showHistory = false }) { Text("关闭") } },
        )
    }
    val isNew = current == null
    var mode by remember { mutableStateOf(selected.mode) }
    var rememberThread by remember { mutableStateOf(prefs.remembered != PermissionMode.INHERIT) }
    var changeDefault by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = { if (!saving) open = false }, sheetState = sheet) {
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).navigationBarsPadding().padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("权限模式", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (historyKey != null) TextButton(onClick = { showHistory = true }) { Text("审批记录") }
            }
            Text(serverName + if (isNew) " · 新建任务" else " · 当前权限 " + current.text,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (current?.danger == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(12.dp))
                if ((current?.danger == true || selected.danger) && !running) {
                    OutlinedButton(onClick = {
                        mode = PermissionMode.MANUAL
                        changeDefault = false
                    }, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
                        Text("改选手动审批")
                    }
                    Text("请点击应用并开启新回合。此操作不会自动修改其他会话或已保存的新会话默认值。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (running) Text("当前任务正在运行。追加指令和排队不会更改权限，请在回合结束后切换。")
                else Text(if (isNew) "创建任务时生效。" else "从下一次新回合生效，服务端可能沿用此权限。要收回权限，请明确选择受限模式再发送。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (selected.mode == null) Text(
                    if (isNew) "选择预设将重置自定义审批和沙箱设置，包括线程配置中的对应字段。"
                    else "选择预设将重置自定义审批、额外可写目录与网络授权。",
                    style = MaterialTheme.typography.bodySmall)
                Column(Modifier.selectableGroup().padding(vertical = 6.dp)) {
                    PermissionMode.entries.forEach { option ->
                        val danger = option == PermissionMode.FULL
                        val inheritNew = isNew && option == PermissionMode.INHERIT
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = option == mode, enabled = !saving && !running,
                                role = Role.RadioButton,
                                onClick = { mode = option; changeDefault = false },
                            ).padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option == mode, onClick = null, enabled = !saving && !running)
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(if (inheritNew) "服务器默认" else option.label, style = MaterialTheme.typography.titleSmall,
                                    color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                                Text(if (inheritNew) "由服务器决定新会话权限。" else option.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                HorizontalDivider()
                if (!isNew) ScopeSwitch("记住当前会话设置", rememberThread && mode != PermissionMode.INHERIT,
                    !saving && !running && mode != null && mode != PermissionMode.INHERIT) { rememberThread = it }
                if (!isNew && prefs.remembered != PermissionMode.INHERIT && (!rememberThread || mode == PermissionMode.INHERIT)) {
                    Text("应用后将清除本机记忆，服务端已有权限不会自动撤销。", style = MaterialTheme.typography.bodySmall)
                }
                val reset = mode == PermissionMode.INHERIT
                ScopeSwitch(if (reset) "清除新会话默认值" else "设为新会话默认值", changeDefault,
                    !saving && !running && mode != null && (!reset || prefs.newTasks != PermissionMode.INHERIT)) {
                    changeDefault = it
                }
                Text("仅本机此服务器 · 新会话默认使用 " +
                    if (prefs.newTasks == PermissionMode.INHERIT) "服务器设置" else prefs.newTasks.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (prefs.newTasks == PermissionMode.FULL) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            Spacer(Modifier.height(12.dp))
            PermissionApplyButton(
                text = if (saving) "保存中…" else "应用权限",
                enabled = enabled && !running && !saving && mode != null,
                dangerous = mode == PermissionMode.FULL,
                scopeDescription = buildString {
                    append(serverName)
                    if (rememberThread && !isNew) append(" · 记住当前会话")
                    if (changeDefault) append(" · 所有新会话默认放行")
                },
            ) {
                val choice = PermissionSelection(requireNotNull(mode), !isNew && rememberThread, changeDefault)
                saving = true
                scope.launch {
                    try {
                        runSuspendCatching { apply(choice) }
                            .onSuccess { open = false }
                            .onFailure { error = "保存失败，请检查会话状态后重试。" }
                    } finally { saving = false }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ScopeSwitch(text: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = change).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun PermissionApplyButton(
    text: String,
    dangerous: Boolean,
    enabled: Boolean = true,
    scopeDescription: String = "",
    apply: () -> Unit,
) {
    var confirm by remember(dangerous, scopeDescription, enabled) { mutableStateOf(false) }
    Button(
        modifier = Modifier.fillMaxWidth(), enabled = enabled,
        colors = if (dangerous) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            else ButtonDefaults.buttonColors(),
        onClick = { if (dangerous) confirm = true else apply() },
    ) { Text(text) }
    if (confirm && enabled) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("确认解除沙箱限制？") },
        text = { Text(listOf(scopeDescription,
            "Codex 可访问主机账户可读写的文件和网络。配合「从不询问」时，操作可直接执行。此权限可能延续到后续回合。",
        ).filter(String::isNotBlank).joinToString("\n\n")) },
        confirmButton = {
            TextButton(onClick = { confirm = false; apply() }) {
                Text("确认放行", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}
