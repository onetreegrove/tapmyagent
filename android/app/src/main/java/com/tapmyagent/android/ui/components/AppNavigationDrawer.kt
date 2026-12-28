@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.components

import androidx.compose.foundation.layout.*
import com.tapmyagent.android.domain.ServerProfile
import com.tapmyagent.android.domain.ThreadAttention
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.R
import com.tapmyagent.android.domain.ThreadAttentionState
import com.tapmyagent.android.domain.ThreadSummary
import com.tapmyagent.android.ui.screens.home.HomeUiState
import com.tapmyagent.android.ui.screens.home.HomeViewModel

internal val AppNavigationDrawerWidth = 360.dp

sealed interface DrawerActiveTarget {
    val serverId: String
    data class Thread(override val serverId: String, val threadId: String) : DrawerActiveTarget
}

@Composable
fun AppNavigationDrawer(
    state: HomeUiState,
    viewModel: HomeViewModel,
    loadTasks: suspend (String) -> List<ThreadSummary>,
    recoveryCount: (String) -> Long,
    onOpenTask: (String, String, Boolean) -> Unit,
    serverAttention: (String) -> Map<String, ThreadAttentionState>,
    unavailable: Set<String>,
    activeTarget: DrawerActiveTarget?,
    isWideLayout: Boolean,
    onNewConversation: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onNewProjectTask: (String, String?, String?) -> Unit,
    onSelectServer: (String) -> Unit,
    onEditServer: (String) -> Unit,
    onRemoveServer: (String) -> Unit,
    onAddServer: () -> Unit,
    onOpenSettings: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val server = state.activeServer
    val selected = (activeTarget as? DrawerActiveTarget.Thread)?.takeIf { it.serverId == server?.id }?.threadId
    val lists = rememberActivityLists(state)
    var tasksOpen by rememberSaveable(server?.id) { mutableStateOf(false) }
    if (tasksOpen && server != null) {
        TaskCenterSheet(
            server = server, status = state.connectionStatuses[server.id], recent = state.recentThreads,
            attention = state.threadAttention, load = loadTasks, onReconnect = { viewModel.reconnectServer(server.id) },
            onDismiss = { tasksOpen = false }, recoveryCount = { recoveryCount(server.id) },
            others = state.gateways.flatMap { it.targets }.filter {
                it.id != server.id && it.engine.available && it.gateway.id !in unavailable
            },
            serverAttention = serverAttention,
            onOpen = { host, id, pending ->
                tasksOpen = false
                onOpenTask(host, id, pending)
            },
        )
    }
    val content: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.fillMaxHeight().padding(horizontal = 12.dp)) {
            Spacer(Modifier.height(12.dp))
            if (state.gateways.isEmpty()) {
                Text(stringResource(R.string.app_name), Modifier.padding(12.dp), style = MaterialTheme.typography.titleLarge)
                NavigationDrawerItem(
                    label = { Text("添加服务器") }, selected = false, onClick = onAddServer,
                    icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                )
            } else {
                CollapsibleDrawerServerFooter(
                    modifier = Modifier.weight(1f),
                    resetKey = server?.id,
                    forceVisible = !lists.canScrollBackward,
                    footer = { footerModifier ->
                        Column(footerModifier) {
                            Spacer(Modifier.height(8.dp))
                            ServerSelector(
                                gateways = state.gateways, unavailable = unavailable, onRefresh = viewModel::refreshGateway,
                                activeServer = server, statuses = state.connectionStatuses,
                                taskCounts = { target ->
                                    if (state.servers.size > 1) EngineTaskCounts(
                                        target, target.gateway.id in unavailable,
                                        state.allAttention[target.id].orEmpty(), loadTasks,
                                    )
                                },
                                onSelect = onSelectServer, onReconnect = viewModel::reconnectServer,
                                onEdit = onEditServer, onDelete = onRemoveServer,
                                onOpenSettings = { viewModel.showRecent(); onOpenSettings(it) },
                                onAdd = onAddServer, modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                    },
                ) { padding ->
                    if (server == null) DrawerEmptyMessage("暂无可用引擎，请在服务器列表中刷新")
                    else ActivityBrowser(
                        state, viewModel, onOpenConversation, listState = lists, padding = padding,
                        activeId = selected, onNew = onNewConversation, onNewProject = onNewProjectTask,
                        onTasks = { tasksOpen = true },
                    )
                }
            }
        }
    }
    val sheet = modifier.fillMaxHeight().widthIn(max = AppNavigationDrawerWidth)
    if (isWideLayout) DismissibleDrawerSheet(sheet, drawerContainerColor = MaterialTheme.colorScheme.surface, content = content)
    else ModalDrawerSheet(sheet, drawerContainerColor = MaterialTheme.colorScheme.surface, content = content)
}

@Composable
private fun EngineTaskCounts(
    target: ServerProfile,
    offline: Boolean,
    notices: Map<String, ThreadAttentionState>,
    loadTasks: suspend (String) -> List<ThreadSummary>,
) {
    var snapshot by remember(target.id) { mutableStateOf(emptyList<ThreadSummary>()) }
    LaunchedEffect(target.id, target.engine.available, offline) {
        if (!target.engine.available || offline) return@LaunchedEffect
        while (true) {
            com.tapmyagent.android.util.runSuspendCatching { loadTasks(target.id) }
                .onSuccess { snapshot = it }
            kotlinx.coroutines.delay(30_000)
        }
    }
    val waitingIds = snapshot.filter { it.activeFlags.isNotEmpty() }.map { it.id }.toSet() +
        notices.filterValues { it.attention == ThreadAttention.NEEDS_INPUT }.keys
    val activeIds = snapshot.filter { it.status == com.tapmyagent.android.domain.ThreadRuntimeStatus.ACTIVE }
        .map { it.id }.toSet() + notices.filterValues { it.attention == ThreadAttention.RUNNING }.keys
    val waiting = waitingIds.size
    val running = (activeIds - waitingIds).size
    val counts = listOfNotNull(
        if (waiting > 0) "待处理 $waiting" else null,
        if (running > 0) "运行 $running" else null,
    )
    if (counts.isNotEmpty()) Text(
        counts.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
