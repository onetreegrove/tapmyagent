package com.tapmyagent.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Add
import kotlinx.coroutines.launch
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.*
import com.tapmyagent.android.ui.screens.home.ActivityRow
import com.tapmyagent.android.ui.screens.home.HomeUiState
import com.tapmyagent.android.ui.screens.home.HomeViewModel
import com.tapmyagent.android.ui.screens.home.groupKey
import com.tapmyagent.android.ui.screens.home.rows

private data class ThreadActionSelection(val threadId: String, val title: String, val draftKey: DraftKey?)

@Composable
internal fun rememberActivityLists(state: HomeUiState): LazyListState {
    val lists = remember { mutableMapOf<Triple<String?, Boolean, Boolean>, LazyListState>() }
    val id = Triple(state.activeServerId, state.byProject, state.filter.isRecent)
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { com.tapmyagent.android.data.local.TaskPreferences(context) }
    val list = lists.getOrPut(id) {
        val position = state.activeServerId?.takeIf { state.filter.isRecent }?.let { prefs.listPosition(it, state.byProject) }
        LazyListState(position?.first ?: 0, position?.second ?: 0)
    }
    LaunchedEffect(list) {
        val server = state.activeServerId ?: return@LaunchedEffect
        if (!state.filter.isRecent) return@LaunchedEffect
        snapshotFlow { list.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && list.layoutInfo.totalItemsCount > 1) {
                prefs.saveListPosition(server, state.byProject, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
            }
        }
    }
    LaunchedEffect(state.filter, list) {
        if (!state.filter.isRecent) list.scrollToItem(0)
    }
    return list
}

@Composable
private fun ActivitySwitch(byProject: Boolean, change: (Boolean) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier) {
        val label = MaterialTheme.typography.labelLarge
        val compact = maxWidth / 2 < with(LocalDensity.current) { label.fontSize.toDp() * 4 + 16.dp }
        val showIcons = maxWidth / 2 >= with(LocalDensity.current) { label.fontSize.toDp() * 4 + 38.dp }
        Row(Modifier.fillMaxWidth().selectableGroup().background(colors.surfaceContainer, RoundedCornerShape(16.dp)).padding(3.dp)) {
            for (project in listOf(false, true)) {
                val selected = project == byProject
                val tint = if (selected) colors.onSurface else colors.onSurfaceVariant
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(13.dp))
                        .background(if (selected) colors.surface else Color.Transparent)
                        .selectable(selected, role = Role.Tab, onClick = { change(project) })
                        .heightIn(min = 44.dp).padding(horizontal = 3.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (showIcons) {
                        Icon(if (project) Icons.Rounded.Folder else Icons.Rounded.History, null, Modifier.size(17.dp), tint = tint)
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(if (project) "按项目" else if (compact) "聊天" else "聊天记录", maxLines = 1, style = label, color = tint)
                }
            }
        }
    }
}

@Composable
internal fun ActivityBrowser(
    state: HomeUiState,
    viewModel: HomeViewModel,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberActivityLists(state),
    padding: PaddingValues = PaddingValues(),
    activeId: String? = null,
    onNew: (() -> Unit)? = null,
    onNewProject: ((String, String?, String?) -> Unit)? = null,
    onTasks: (() -> Unit)? = null,
) {
    val server = state.activeServer ?: return
    val caps = server.engine.capabilities
    val canCreate = caps.newThreads && caps.runtimeTools
    val feed = state.visibleFeed
    var searching by rememberSaveable(server.id) { mutableStateOf(false) }
    var actions by remember(server.id) { mutableStateOf<ThreadActionSelection?>(null) }
    fun exitSearch() {
        searching = false
        viewModel.showRecent()
    }
    fun open(id: String) {
        onOpen(id)
    }
    val prefs = viewModel.tasks
    var advanced by remember(server.id) { mutableStateOf(false) }
    var overflow by remember(server.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var pinIds by remember(server.id) { mutableStateOf(prefs.pinned(server.id)) }
    var extraPins by remember(server.id) { mutableStateOf(emptyList<ThreadSummary>()) }
    SideEffect { pinIds = prefs.pinned(server.id) }
    LaunchedEffect(pinIds, feed.snapshotId) {
        if (pinIds.any { feed.find(it) == null }) {
            com.tapmyagent.android.util.runSuspendCatching { viewModel.pins(server.id) }.onSuccess { extraPins = it }
        }
    }
    val pins = pinIds.mapNotNull { id -> feed.find(id) ?: extraPins.find { it.id == id } }
    val searchSession = remember(server.id) { SearchSession() }
    if (advanced) SearchTools(state, viewModel, searchSession) { advanced = false }
    val expanded = state.expanded
    val rows = remember(feed, state.byProject, expanded, activeId) {
        feed.rows(state.byProject, expanded, activeId)
    }
    val drafts = state.activeDrafts
    val draftMap = remember(drafts) { threadDraftsById(drafts) }
    val newDrafts = if (canCreate && onNewProject != null) drafts.filter { it.key.target is DraftTarget.NewTask } else emptyList()
    val unlisted = remember(feed.missingDraftIds, drafts) {
        unlistedThreadDrafts(feed.missingDraftIds, drafts)
    }
    val recent = state.filter.isRecent
    val targetIndex = rows.indexOfFirst { it is ActivityRow.Thread && it.thread.id == activeId }
    val activeGroup = feed.find(activeId)?.groupKey(state.byProject)
    val ready = targetIndex >= 0 && feed.pages[activeGroup]?.let { it.threads.isNotEmpty() || it.failed } == true
    val located = remember(server.id, activeId) { mutableSetOf<Boolean>() }
    LaunchedEffect(server.id, activeId, state.byProject, recent, ready) {
        if (recent && ready && state.byProject !in located) {
            val before = (if (onTasks != null) 1 else 0) + newDrafts.size +
                (if (newDrafts.isNotEmpty()) 1 else 0) + unlisted.size + if (pins.isEmpty()) 0 else pins.size + 1
            val index = before + targetIndex
            if (!listState.canScrollBackward && listState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                listState.scrollToItem((index - 1).coerceAtLeast(0))
            }
            located.add(state.byProject)
        }
    }

    Column(modifier.fillMaxHeight()) {
        if (!recent) {
            DrawerSearchHeader(!caps.runtimeTools, state.searchTerm, state.showArchived,
                viewModel::search, viewModel::setArchived, ::exitSearch, autoFocus = searching)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            ActivitySwitch(state.byProject, viewModel::changeView, Modifier.weight(1f))
            if (recent) {
                IconButton(onClick = {
                    searching = true
                    viewModel.enterSearch()
                }) { Icon(Icons.Rounded.Search, "搜索项目或会话") }
                if (canCreate && onNew != null) IconButton(onClick = onNew) { Icon(Icons.Rounded.Add, "新建任务") }
            } else TextButton({ advanced = true }) { Text("高级搜索") }
            Box {
                IconButton({ overflow = true }) { Icon(Icons.Rounded.MoreVert, "列表操作") }
                DropdownMenu(overflow, { overflow = false }) {
                    Text("共 " + state.groups.sumOf { it.count } + " 条", Modifier.padding(16.dp), style = MaterialTheme.typography.labelMedium)
                    DropdownMenuItem({ Text("全部展开") }, { viewModel.expandAll(true); overflow = false })
                    DropdownMenuItem({ Text("全部收起") }, { viewModel.expandAll(false); overflow = false })
                    DropdownMenuItem({ Text("跨引擎与正文搜索") }, { advanced = true; overflow = false })
                    DropdownMenuItem({ Text("清除本引擎阅读缓存和搜索记录") }, {
                        searchSession.clear()
                        scope.launch { viewModel.cache.clear(server.id) }
                        overflow = false
                    })
                }
            }
        }
        if (feed.cached) Text("缓存记录 · 等待同步", style = MaterialTheme.typography.labelSmall)
        if (state.connectionStatuses[server.id] is ConnectionStatus.Failed) {
            TextButton(onClick = { viewModel.reconnectServer(server.id) }) { Text("连接已断开，点击重连") }
        }
        if (state.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        RefreshableDrawerList(
            state = listState, isRefreshing = state.isRefreshing, enabled = !state.isLoading,
            onRefresh = viewModel::refresh, contentPadding = padding, modifier = Modifier.weight(1f),
        ) {
            if (recent) {
                if (onTasks != null) item("tasks") { TaskCenterEntry(state.recentThreads, state.threadAttention, onTasks) }
                if (pins.isNotEmpty()) item("pin-group") { DrawerSectionTitle("置顶 · " + pins.size) }
                items(pins, key = { "pin:" + it.id }) { thread ->
                    DrawerThreadItem(thread, draftMap[thread.id], state.threadAttention[thread.id]?.attention, activeId == thread.id,
                        showProject = true, onClick = { open(thread.id) },
                        onMenu = { actions = ThreadActionSelection(thread.id, thread.title, draftMap[thread.id]?.key) })
                }
                if (newDrafts.isNotEmpty()) item("drafts") { DrawerSectionTitle("项目草稿 · " + newDrafts.size) }
                items(newDrafts, key = { "new:" + it.key.target.id }) { draft ->
                    val project = state.draftProject(draft)
                    val manual = draft.key.matchesProject(server.webSocketUrl, draft.cwd, null)
                    val path = project?.path ?: draft.cwd.takeIf { manual }.orEmpty()
                    val title = project?.name ?: when {
                        !manual -> "待恢复草稿 · 重新选择项目"
                        path.isNotBlank() -> projectName(path)
                        else -> "未选择项目"
                    }
                    val edit = { onNewProject!!.invoke(path, project?.projectId, draft.key.target.id) }
                    DrawerDraftThreadItem(
                        draft.copy(contextTitle = title, cwd = ""),
                        null, false, edit, edit,
                    )
                }
                items(unlisted, key = { "draft:" + it.key.target.id }) { draft ->
                    val id = draft.key.target.id
                    DrawerDraftThreadItem(draft, state.threadAttention[id]?.attention, activeId == id,
                        { open(id) }, { actions = ThreadActionSelection(id, draft.contextTitle, draft.key) })
                }
            }
            if (!state.isLoading && rows.isEmpty()) item("empty") {
                DrawerEmptyMessage(if (state.filter.isRecent) "暂无会话" else "没有匹配的项目或会话")
            }
            rows.forEach { row ->
                if (row is ActivityRow.Header) {
                    stickyHeader(key = row.key) {
                        Surface(color = MaterialTheme.colorScheme.surface) {
                        val group = row.group
                        val project = group as? ActivityProject
                        ActivityGroupHeader(
                            group = group,
                            canCreate = canCreate && onNewProject != null && !project?.path.isNullOrBlank() && !state.showArchived,
                            expanded = group.key in expanded, active = activeGroup == group.key,
                            onToggle = { viewModel.toggleGroup(group.key) },
                            onNewTask = {
                                exitSearch()
                                if (project != null) {
                                    prefs.rememberProject(server.id, project.preferenceId)
                                    onNewProject?.invoke(project.path, project.projectId, null)
                                }
                            },
                        )
                        }
                    }
                } else item(key = row.key, contentType = row.javaClass) {
                    when (row) {
                    is ActivityRow.Header -> Unit
                    is ActivityRow.Thread -> {
                        val thread = row.thread
                        val draft = draftMap[thread.id]
                        DrawerThreadItem(
                            thread, draft, state.threadAttention[thread.id]?.attention, activeId == thread.id,
                            query = state.searchTerm, showProject = !state.byProject, onClick = { open(thread.id) },
                            onMenu = { actions = ThreadActionSelection(thread.id, thread.title, draft?.key) },
                        )
                    }
                    is ActivityRow.More -> when {
                        row.group.count == 0 -> Text("暂无会话", Modifier.padding(start = 46.dp, bottom = 12.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        row.page == null || row.page.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp))
                        else -> TextButton(onClick = { viewModel.loadGroup(row.group.key, more = true) },
                            modifier = Modifier.padding(start = 36.dp)) {
                            Text(if (row.page.failed) "加载失败，点击重试" else "加载更多 · 剩余 ${row.remaining} 条")
                        }
                    }
                    }
                }
            }
        }
    }
    actions?.let { item ->
        ThreadActionsDialog(
            !caps.runtimeTools, item.threadId, item.title, state.showArchived,
            onDismiss = { actions = null },
            shortcuts = {
                val id = item.threadId
                val pinned = id in pinIds
                val muted = prefs.muted(server.id, id)
                Row {
                    TextButton({
                        pinIds = if (pinned) pinIds - id else pinIds + id
                        prefs.pin(server.id, pinIds)
                        actions = null
                    }) { Text(if (pinned) "取消置顶" else "置顶") }
                    TextButton({ prefs.mute(server.id, id, !muted); actions = null }) { Text(if (muted) "恢复提醒" else "静音") }
                    if (state.threadAttention[id] == null) TextButton({
                        viewModel.unread(server.id, id)
                        actions = null
                    }) { Text("标为未读") }
                }
            },
            onRename = { viewModel.renameConversation(item.threadId, it); actions = null },
            onFork = { viewModel.forkConversation(item.threadId); actions = null },
            onArchive = { viewModel.archiveConversation(item.threadId); actions = null },
            onDelete = { viewModel.deleteConversation(item.threadId); actions = null },
            onDiscardDraft = item.draftKey?.let { key -> { viewModel.deleteDraft(key); actions = null } },
        )
    }
}
