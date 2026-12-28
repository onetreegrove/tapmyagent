@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ServerProfile
import com.tapmyagent.android.domain.GatewayProfile

@Composable
fun ServerSelector(
    gateways: List<GatewayProfile>,
    unavailable: Set<String>,
    onRefresh: (String) -> Unit,
    activeServer: ServerProfile?,
    statuses: Map<String, ConnectionStatus>,
    taskCounts: @Composable (ServerProfile) -> Unit,
    onSelect: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpenSettings: (String) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    var actionsServer by remember { mutableStateOf<GatewayProfile?>(null) }
    var deletingServer by remember { mutableStateOf<GatewayProfile?>(null) }
    val activeStatus = activeServer?.id?.let(statuses::get) ?: ConnectionStatus.Disconnected

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = {
            expanded = it
            if (!it) actionsServer = null
        },
        modifier = modifier,
    ) {
        Surface(
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth()
                .heightIn(min = 56.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (activeStatus !is ConnectionStatus.Connected) {
                    ConnectionIndicator(activeStatus)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = activeServer?.name ?: "请选择服务器",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = activeServer?.gateway?.root ?: "打开列表选择引擎",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Icon(Icons.Rounded.ExpandMore, contentDescription = "切换服务器")
            }
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                expanded = false
                actionsServer = null
            },
        ) {
            gateways.forEach { gateway ->
                val selected = activeServer?.takeIf { it.gateway.id == gateway.id }
                val status = statuses[selected?.id] ?: ConnectionStatus.Disconnected
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(gateway.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(when {
                            gateway.id in unavailable -> "目录连接中断 · 等待重连"
                            gateway.engines.isEmpty() -> "暂无已授权的引擎"
                            else -> gateway.root
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { onRefresh(gateway.id) }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新引擎列表")
                    }
                    androidx.compose.foundation.layout.Box {
                        IconButton(onClick = { actionsServer = gateway }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "管理 ${gateway.name}")
                        }
                        ServerActionsMenu(
                            settings = selected?.engine?.capabilities?.runtimeTools == true,
                            selected = selected != null,
                            expanded = actionsServer?.id == gateway.id,
                            status = status,
                            onDismiss = { actionsServer = null },
                            onOpenSettings = {
                                actionsServer = null
                                expanded = false
                                selected?.let { onOpenSettings(it.id) }
                            },
                            onReconnect = {
                                actionsServer = null
                                expanded = false
                                selected?.let { onReconnect(it.id) }
                            },
                            onEdit = {
                                actionsServer = null
                                expanded = false
                                onEdit(gateway.id)
                            },
                            onDelete = {
                                actionsServer = null
                                expanded = false
                                deletingServer = gateway
                            },
                        )
                    }
                }
                gateway.targets.forEach { target ->
                    val engine = target.engine
                    DropdownMenuItem(
                        enabled = engine.available,
                        text = {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(engine.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(when {
                                        gateway.id in unavailable -> "上次记录"
                                        statuses[target.id] is ConnectionStatus.Failed -> "连接失败"
                                        engine.available && !engine.capabilities.runtimeTools && !engine.capabilities.submit -> "只读"
                                        else -> engine.statusLabel
                                    }, style = MaterialTheme.typography.bodySmall)
                                }
                                if (expanded) taskCounts(target)
                            }
                        },
                        leadingIcon = {
                            if (target.id == selected?.id) Icon(Icons.Rounded.Check, contentDescription = "当前引擎")
                            else Spacer(Modifier.width(24.dp))
                        },
                        onClick = {
                            expanded = false
                            onSelect(target.id)
                        },
                    )
                }
                HorizontalDivider()
            }
            DropdownMenuItem(
                text = { Text("添加服务器") },
                leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                onClick = {
                    expanded = false
                    onAdd()
                },
            )
        }
    }

    deletingServer?.let { server ->
        AlertDialog(
            onDismissRequest = { deletingServer = null },
            title = { Text("删除服务器") },
            text = { Text("确定删除 ${server.name} 吗？本机将移除该服务器的全部引擎、草稿和设备凭证。服务器端授权需单独撤销。") },
            confirmButton = {
                Button(
                    onClick = {
                        deletingServer = null
                        onDelete(server.id)
                    },
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deletingServer = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun ServerActionsMenu(
    settings: Boolean,
    selected: Boolean,
    expanded: Boolean,
    status: ConnectionStatus,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val settingsEnabled = isServerSettingsEnabled(status)

    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (settings) DropdownMenuItem(
            text = {
                Column {
                    Text("服务器设置")
                    if (!settingsEnabled) {
                        Text(
                            text = "连接后可用",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            },
            leadingIcon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
            enabled = settingsEnabled,
            onClick = onOpenSettings,
        )
        if (selected) DropdownMenuItem(
            text = { Text("重新连接") },
            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
            onClick = onReconnect,
        )
        DropdownMenuItem(
            text = { Text("编辑连接") },
            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
            onClick = onEdit,
        )
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text("删除服务器", color = MaterialTheme.colorScheme.error) },
            leadingIcon = {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            onClick = onDelete,
        )
    }
}

internal fun isServerSettingsEnabled(status: ConnectionStatus): Boolean =
    status is ConnectionStatus.Connected
