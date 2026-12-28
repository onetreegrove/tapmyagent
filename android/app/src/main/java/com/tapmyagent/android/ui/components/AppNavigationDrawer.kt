@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.tapmyagent.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DismissibleDrawerSheet
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.R
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.DraftKey
import com.tapmyagent.android.domain.DraftSummary
import com.tapmyagent.android.domain.DraftTarget
import com.tapmyagent.android.domain.RecentProject
import com.tapmyagent.android.domain.ServerProfile
import com.tapmyagent.android.domain.GatewayProfile
import com.tapmyagent.android.domain.ThreadAttentionState
import com.tapmyagent.android.domain.ThreadSummary
import com.tapmyagent.android.domain.projectName

internal val AppNavigationDrawerWidth = 360.dp

@Composable
fun AppNavigationDrawer(
    loadTasks: suspend (String) -> List<ThreadSummary>,
    recoveryCount: (String) -> Long,
    onOpenTask: (String, String, Boolean) -> Unit,
    serverAttention: (String) -> Map<String, ThreadAttentionState>,
    gateways: List<GatewayProfile>,
    unavailable: Set<String>,
    onRefreshGateway: (String) -> Unit,
    activeServer: ServerProfile?,
    connectionStatuses: Map<String, ConnectionStatus>,
    projects: List<RecentProject>,
    threads: List<ThreadSummary>,
    recentThreads: List<ThreadSummary>,
    drafts: List<DraftSummary>,
    threadAttention: Map<String, ThreadAttentionState>,
    searchTerm: String,
    showArchived: Boolean,
    isLoading: Boolean,
    isRefreshing: Boolean,
    isLoadingMore: Boolean,
    hasMore: Boolean,
    activeTarget: DrawerActiveTarget?,
    isWideLayout: Boolean,
    onNewConversation: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onDeleteDraft: (DraftKey) -> Unit,
    onNewProjectTask: (String) -> Unit,
    onSearch: (String) -> Unit,
    onShowArchived: (Boolean) -> Unit,
    onShowRecent: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onRenameConversation: (threadId: String, name: String) -> Unit,
    onForkConversation: (String) -> Unit,
    onArchiveConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onSelectServer: (String) -> Unit,
    onReconnectServer: (String) -> Unit,
    onEditServer: (String) -> Unit,
    onRemoveServer: (String) -> Unit,
    onAddServer: () -> Unit,
    onOpenSettings: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetModifier = modifier.fillMaxHeight().widthIn(max = AppNavigationDrawerWidth)
    val content: @Composable ColumnScope.() -> Unit = {
        DrawerContent(
            loadTasks = loadTasks,
            recoveryCount = recoveryCount,
            onOpenTask = onOpenTask,
            serverAttention = serverAttention,
            gateways = gateways,
            unavailable = unavailable,
            onRefreshGateway = onRefreshGateway,
            activeServer = activeServer,
            connectionStatuses = connectionStatuses,
            projects = projects,
            threads = threads,
            recentThreads = recentThreads,
            drafts = drafts,
            threadAttention = threadAttention,
            searchTerm = searchTerm,
            showArchived = showArchived,
            isLoading = isLoading,
            isRefreshing = isRefreshing,
            isLoadingMore = isLoadingMore,
            hasMore = hasMore,
            activeTarget = activeTarget,
            onNewConversation = onNewConversation,
            onOpenConversation = onOpenConversation,
            onDeleteDraft = onDeleteDraft,
            onNewProjectTask = onNewProjectTask,
            onSearch = onSearch,
            onShowArchived = onShowArchived,
            onShowRecent = onShowRecent,
            onRefresh = onRefresh,
            onLoadMore = onLoadMore,
            onRenameConversation = onRenameConversation,
            onForkConversation = onForkConversation,
            onArchiveConversation = onArchiveConversation,
            onDeleteConversation = onDeleteConversation,
            onSelectServer = onSelectServer,
            onReconnectServer = onReconnectServer,
            onEditServer = onEditServer,
            onRemoveServer = onRemoveServer,
            onAddServer = onAddServer,
            onOpenSettings = onOpenSettings,
        )
    }

    if (isWideLayout) {
        DismissibleDrawerSheet(
            modifier = sheetModifier,
            drawerContainerColor = MaterialTheme.colorScheme.surface,
            content = content,
        )
    } else {
        ModalDrawerSheet(
            modifier = sheetModifier,
            drawerContainerColor = MaterialTheme.colorScheme.surface,
            content = content,
        )
    }
}

private enum class DrawerPage {
    RECENT,
    SEARCH,
}

sealed interface DrawerActiveTarget {
    val serverId: String

    data class Thread(
        override val serverId: String,
        val threadId: String,
    ) : DrawerActiveTarget
}

internal data class ThreadActionSelection(
    val threadId: String,
    val title: String,
    val archived: Boolean,
    val draftKey: DraftKey? = null,
)

@Composable
private fun ColumnScope.DrawerContent(
    loadTasks: suspend (String) -> List<ThreadSummary>,
    recoveryCount: (String) -> Long,
    onOpenTask: (String, String, Boolean) -> Unit,
    serverAttention: (String) -> Map<String, ThreadAttentionState>,
    gateways: List<GatewayProfile>,
    unavailable: Set<String>,
    onRefreshGateway: (String) -> Unit,
    activeServer: ServerProfile?,
    connectionStatuses: Map<String, ConnectionStatus>,
    projects: List<RecentProject>,
    threads: List<ThreadSummary>,
    recentThreads: List<ThreadSummary>,
    drafts: List<DraftSummary>,
    threadAttention: Map<String, ThreadAttentionState>,
    searchTerm: String,
    showArchived: Boolean,
    isLoading: Boolean,
    isRefreshing: Boolean,
    isLoadingMore: Boolean,
    hasMore: Boolean,
    activeTarget: DrawerActiveTarget?,
    onNewConversation: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onDeleteDraft: (DraftKey) -> Unit,
    onNewProjectTask: (String) -> Unit,
    onSearch: (String) -> Unit,
    onShowArchived: (Boolean) -> Unit,
    onShowRecent: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onRenameConversation: (threadId: String, name: String) -> Unit,
    onForkConversation: (String) -> Unit,
    onArchiveConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onSelectServer: (String) -> Unit,
    onReconnectServer: (String) -> Unit,
    onEditServer: (String) -> Unit,
    onRemoveServer: (String) -> Unit,
    onAddServer: () -> Unit,
    onOpenSettings: (String) -> Unit,
) {
    var drawerPage by rememberSaveable(activeServer?.id) { mutableStateOf(DrawerPage.RECENT) }
    var tasksOpen by rememberSaveable(activeServer?.id) { mutableStateOf(false) }
    if (tasksOpen && activeServer != null) {
        TaskCenterSheet(
            server = activeServer,
            status = connectionStatuses[activeServer.id],
            recent = recentThreads,
            attention = threadAttention,
            load = loadTasks,
            onReconnect = { onReconnectServer(activeServer.id) },
            onDismiss = { tasksOpen = false },
            recoveryCount = { recoveryCount(activeServer.id) },
            others = gateways.flatMap { it.targets }.filter { it.id != activeServer.id && connectionStatuses[it.id] is ConnectionStatus.Connected },
            serverAttention = serverAttention,
            onOpen = { host, id, pending ->
                tasksOpen = false
                onOpenTask(host, id, pending)
            },
        )
    }
    var groupByProject by rememberSaveable { mutableStateOf(false) }
    var expandedProjects by remember(activeServer?.id) { mutableStateOf(emptySet<String>()) }
    var selectedThread by remember(activeServer?.id) { mutableStateOf<ThreadActionSelection?>(null) }
    val recentListState = key(activeServer?.id, DrawerPage.RECENT) { rememberLazyListState() }
    val searchListState = key(activeServer?.id, DrawerPage.SEARCH) { rememberLazyListState() }
    val drawerListState = when (drawerPage) {
        DrawerPage.RECENT -> recentListState
        DrawerPage.SEARCH -> searchListState
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    fun leaveSearch() {
        focusManager.clearFocus()
        keyboardController?.hide()
        onShowRecent()
    }

    fun showRecent() {
        if (drawerPage == DrawerPage.SEARCH) leaveSearch()
        drawerPage = DrawerPage.RECENT
    }

    fun leaveTransientPage() {
        showRecent()
    }

    val activeThreadId = (activeTarget as? DrawerActiveTarget.Thread)
        ?.takeIf { it.serverId == activeServer?.id }
        ?.threadId

    val drawerBody: @Composable ColumnScope.(PaddingValues) -> Unit = { listContentPadding ->
        if (gateways.isNotEmpty() && drawerPage == DrawerPage.SEARCH) {
            DrawerSearchHeader(
                limitedRuntime = activeServer?.engine?.capabilities?.runtimeTools != true,
                searchTerm = searchTerm,
                showArchived = showArchived,
                onSearch = onSearch,
                onShowArchived = onShowArchived,
                onBack = ::showRecent,
            )
        }
        if (isLoading && !isRefreshing) LinearProgressIndicator(Modifier.fillMaxWidth())

        RefreshableDrawerList(
            state = drawerListState,
            isRefreshing = isRefreshing,
            enabled = activeServer != null &&
                !isLoading &&
                !isLoadingMore &&
                (drawerPage == DrawerPage.RECENT || searchTerm.isNotBlank() || showArchived),
            onRefresh = onRefresh,
            modifier = Modifier.weight(1f),
            contentPadding = listContentPadding,
        ) {
            val threadDrafts = threadDraftsById(drafts)
            val unlistedDrafts = unlistedThreadDrafts(recentThreads, drafts)
            if (activeServer != null && drawerPage == DrawerPage.RECENT) {
                item("recent-title") {
                    DrawerRecentHeader(
                        desktop = !activeServer.engine.capabilities.newThreads,
                        groupByProject = groupByProject,
                        refreshEnabled = !isLoading && !isLoadingMore,
                        onNewConversation = onNewConversation,
                        onSearch = { drawerPage = DrawerPage.SEARCH },
                        onGroupByProjectChange = { enabled ->
                            groupByProject = enabled
                            if (enabled) {
                                expandedProjects = emptySet()
                            }
                        },
                        onRefresh = onRefresh,
                    )
                }
                item("task-center") {
                    TaskCenterEntry(recentThreads, threadAttention) { tasksOpen = true }
                }
                val projectsWithDrafts = drafts.filter { it.key.target is DraftTarget.NewTask }
                if (projectsWithDrafts.isNotEmpty()) {
                    item("draft-label") {
                        Text("项目草稿 · " + projectsWithDrafts.size, modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(projectsWithDrafts, key = { "new-draft:" + it.key.target.id }) { draft ->
                        DrawerDraftThreadItem(
                            draft = draft.copy(contextTitle = draft.cwd.takeIf(String::isNotBlank)?.let(::projectName) ?: "未选择项目", cwd = ""),
                            attention = null, selected = false,
                            onClick = { leaveTransientPage(); onNewProjectTask(draft.cwd) },
                            onMenu = { leaveTransientPage(); onNewProjectTask(draft.cwd) },
                        )
                    }
                }
                items(unlistedDrafts, key = { "draft-thread:${it.key.target.id}" }) { draft ->
                    val threadId = draft.key.target.id
                    DrawerDraftThreadItem(
                        draft = draft,
                        attention = threadAttention[threadId]?.attention,
                        selected = isThreadSelected(activeServer.id, threadId, activeTarget),
                        onClick = {
                            leaveTransientPage()
                            onOpenConversation(threadId)
                        },
                        onMenu = {
                            selectedThread = ThreadActionSelection(
                                threadId = threadId,
                                title = draft.contextTitle,
                                archived = false,
                                draftKey = draft.key,
                            )
                        },
                    )
                }
            }
            when {
                activeServer == null && gateways.isNotEmpty() -> {
                    item("no-active-server") {
                        DrawerEmptyMessage("暂无可用引擎，请在服务器列表中刷新")
                    }
                }

                activeServer != null && drawerPage == DrawerPage.SEARCH -> {
                    val hasQuery = searchTerm.isNotBlank() || showArchived
                    if (!hasQuery) {
                        item("search-hint") { DrawerEmptyMessage("输入关键词搜索会话") }
                    } else {
                        item("search-title") {
                            val title = when {
                                showArchived && searchTerm.isNotBlank() -> "已归档搜索结果"
                                showArchived -> "已归档会话"
                                else -> "搜索结果"
                            }
                            DrawerSectionTitle(
                                text = title,
                                refreshEnabled = !isLoading && !isLoadingMore,
                                onRefresh = onRefresh,
                            )
                        }
                        if (!isLoading && threads.isEmpty()) {
                            item("search-empty") { DrawerEmptyMessage("没有匹配的会话") }
                        }
                        items(threads, key = ThreadSummary::id) { thread ->
                            val draft = threadDrafts[thread.id]
                            DrawerThreadItem(
                                thread = thread,
                                draft = draft,
                                attention = threadAttention[thread.id]?.attention,
                                selected = isThreadSelected(activeServer.id, thread.id, activeTarget),
                                showProject = true,
                                onClick = {
                                    leaveTransientPage()
                                    onOpenConversation(thread.id)
                                },
                                onMenu = {
                                    selectedThread = ThreadActionSelection(
                                        threadId = thread.id,
                                        title = thread.title,
                                        archived = showArchived,
                                        draftKey = draft?.key,
                                    )
                                },
                            )
                        }
                    }
                }

                activeServer != null && groupByProject -> {
                    if (!isLoading && projects.isEmpty() && unlistedDrafts.isEmpty()) {
                        item("grouped-empty") {
                            DrawerEmptyMessage("还没有会话")
                        }
                    }
                    items(projects, key = RecentProject::path) { project ->
                        val expanded = project.path in expandedProjects
                        val active = project.threads.any { it.id == activeThreadId }
                        Column {
                            ProjectHeader(
                                project = project,
                                canCreate = activeServer.engine.capabilities.newThreads,
                                expanded = expanded,
                                active = active,
                                onToggle = {
                                    expandedProjects = if (expanded) {
                                        expandedProjects - project.path
                                    } else {
                                        expandedProjects + project.path
                                    }
                                },
                                onNewTask = {
                                    leaveTransientPage()
                                    onNewProjectTask(project.path)
                                },
                            )
                            if (expanded) {
                                project.threads.forEach { thread ->
                                    val draft = threadDrafts[thread.id]
                                    DrawerThreadItem(
                                        thread = thread,
                                        draft = draft,
                                        attention = threadAttention[thread.id]?.attention,
                                        selected = isThreadSelected(activeServer.id, thread.id, activeTarget),
                                        showProject = false,
                                        onClick = {
                                            leaveTransientPage()
                                            onOpenConversation(thread.id)
                                        },
                                        onMenu = {
                                            selectedThread = ThreadActionSelection(
                                                threadId = thread.id,
                                                title = thread.title,
                                                archived = false,
                                                draftKey = draft?.key,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                activeServer != null -> {
                    if (!isLoading && recentThreads.isEmpty() && unlistedDrafts.isEmpty()) {
                        item("recent-empty") {
                            DrawerEmptyMessage("还没有会话")
                        }
                    }
                    items(recentThreads, key = ThreadSummary::id) { thread ->
                        val draft = threadDrafts[thread.id]
                        DrawerThreadItem(
                            thread = thread,
                            draft = draft,
                            attention = threadAttention[thread.id]?.attention,
                            selected = isThreadSelected(activeServer.id, thread.id, activeTarget),
                            showProject = true,
                            onClick = { onOpenConversation(thread.id) },
                            onMenu = {
                                selectedThread = ThreadActionSelection(
                                    threadId = thread.id,
                                    title = thread.title,
                                    archived = false,
                                    draftKey = draft?.key,
                                )
                            },
                        )
                    }
                }
            }

            val canLoadMore = drawerPage != DrawerPage.SEARCH || searchTerm.isNotBlank() || showArchived
            if (hasMore && canLoadMore) {
                item("load-more") {
                    TextButton(
                        onClick = onLoadMore,
                        enabled = !isLoading && !isLoadingMore,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        if (isLoadingMore) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Text("加载更多")
                        }
                    }
                }
            }
        }
    }

    Column(Modifier.fillMaxHeight().padding(horizontal = 12.dp)) {
        Spacer(Modifier.height(12.dp))
        if (gateways.isEmpty()) {
            Text(
                text = stringResource(R.string.app_name),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            NavigationDrawerItem(
                label = { Text("添加服务器") },
                selected = false,
                onClick = onAddServer,
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
            )
            drawerBody(PaddingValues())
        } else {
            CollapsibleDrawerServerFooter(
                modifier = Modifier.weight(1f),
                resetKey = activeServer?.id,
                forceVisible = !drawerListState.canScrollBackward,
                footer = { footerModifier ->
                    Column(footerModifier) {
                        Spacer(Modifier.height(8.dp))
                        ServerSelector(
                            gateways = gateways,
                            unavailable = unavailable,
                            onRefresh = onRefreshGateway,
                            activeServer = activeServer,
                            statuses = connectionStatuses,
                            onSelect = onSelectServer,
                            onReconnect = onReconnectServer,
                            onEdit = onEditServer,
                            onDelete = onRemoveServer,
                            onOpenSettings = { serverId ->
                                leaveTransientPage()
                                onOpenSettings(serverId)
                            },
                            onAdd = onAddServer,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                },
                content = drawerBody,
            )
        }
    }

    selectedThread?.let { thread ->
        ThreadActionsDialog(
            limitedRuntime = activeServer?.engine?.capabilities?.runtimeTools != true,
            threadId = thread.threadId,
            title = thread.title,
            archived = thread.archived,
            onDismiss = { selectedThread = null },
            onRename = {
                onRenameConversation(thread.threadId, it)
                selectedThread = null
            },
            onFork = {
                onForkConversation(thread.threadId)
                selectedThread = null
            },
            onArchive = {
                onArchiveConversation(thread.threadId)
                selectedThread = null
            },
            onDelete = {
                onDeleteConversation(thread.threadId)
                selectedThread = null
            },
            onDiscardDraft = thread.draftKey?.let { draftKey ->
                {
                    onDeleteDraft(draftKey)
                    selectedThread = null
                }
            },
        )
    }
}
