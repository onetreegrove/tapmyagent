@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tapmyagent.android.R
import com.tapmyagent.android.domain.permissionLabel
import com.tapmyagent.android.ui.components.PermissionControl
import com.tapmyagent.android.ui.components.PermissionApplyButton
import com.tapmyagent.android.domain.ApprovalPolicy
import com.tapmyagent.android.domain.ApprovalReviewer
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.DraftAttachment
import com.tapmyagent.android.domain.FeatureEntry
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.Personality
import com.tapmyagent.android.domain.RecentProject
import com.tapmyagent.android.domain.QuickPhrase
import com.tapmyagent.android.domain.SandboxMode
import com.tapmyagent.android.domain.ThreadOptions
import com.tapmyagent.android.domain.UserInputPart
import com.tapmyagent.android.domain.projectName
import com.tapmyagent.android.ui.displayDescriptionRes
import com.tapmyagent.android.ui.displayLabelRes
import com.tapmyagent.android.ui.components.NoticeHostState
import com.tapmyagent.android.ui.components.NoticeScaffold
import com.tapmyagent.android.ui.components.OptionChipRow
import com.tapmyagent.android.ui.components.SettingDescription
import com.tapmyagent.android.ui.components.navigationAttention
import com.tapmyagent.android.ui.ratelimits.RateLimitsUiState
import com.tapmyagent.android.ui.quickphrases.QuickPhraseViewModel
import com.tapmyagent.android.ui.screens.chat.ComposerCommand
import com.tapmyagent.android.ui.screens.chat.ChatImageLoader
import com.tapmyagent.android.ui.screens.chat.ChatImagePreviewDialog
import com.tapmyagent.android.ui.screens.chat.ChatImageSource
import com.tapmyagent.android.ui.screens.chat.ConversationComposer
import com.tapmyagent.android.ui.screens.chat.ConversationFloatingHeader
import com.tapmyagent.android.ui.screens.chat.ShellCommandTarget
import com.tapmyagent.android.ui.screens.chat.composerModelLabel

private val NewTaskComposerCommands = listOf(
    ComposerCommand.SHELL,
    ComposerCommand.PHRASE,
    ComposerCommand.SETTINGS,
    ComposerCommand.ATTACH,
)

internal const val PROJECT_OPTION_PAGE_SIZE = 8

internal fun nextProjectOptionLimit(currentLimit: Int, loadedProjectCount: Int): Int =
    if (loadedProjectCount > currentLimit) {
        currentLimit + PROJECT_OPTION_PAGE_SIZE
    } else {
        loadedProjectCount + PROJECT_OPTION_PAGE_SIZE
    }

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    noticeState: NoticeHostState,
    newTaskViewModel: NewTaskViewModel,
    quickPhraseViewModel: QuickPhraseViewModel,
    rateLimitsState: RateLimitsUiState,
    navigationOpen: Boolean,
    onToggleNavigation: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onAddServer: () -> Unit,
    onRefreshRateLimits: () -> Unit,
    onConsumeRateLimitReset: (String?) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val newTaskState by newTaskViewModel.state.collectAsStateWithLifecycle()
    val quickPhraseState by quickPhraseViewModel.state.collectAsStateWithLifecycle()
    val activeServer = state.activeServer
    val features = activeServer?.engine?.capabilities
    val projectCatalog = features?.desktopProjects == true
    val limitedRuntime = features?.runtimeTools != true
    var showProjectMenu by remember { mutableStateOf(false) }
    var desktop by remember(activeServer?.id) { mutableStateOf<com.tapmyagent.android.domain.DesktopCatalog?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var loadError by remember(activeServer?.id) { mutableStateOf(false) }
    val connected = activeServer != null && state.connectionStatuses[activeServer.id] is ConnectionStatus.Connected
    LaunchedEffect(activeServer?.id, connected, refresh, features) {
        if (activeServer != null && projectCatalog && connected) {
            while (true) {
                com.tapmyagent.android.util.runSuspendCatching { newTaskViewModel.directories(activeServer.id) }
                    .onSuccess { desktop = it; loadError = false }
                    .onFailure { loadError = true }
                kotlinx.coroutines.delay(15000)
            }
        }
    }
    var showCustomPathDialog by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    val imageLoader = remember(newTaskViewModel, newTaskState.serverId) {
        ChatImageLoader(newTaskViewModel::readRemoteFilePreview)
    }
    var imagePreviewSource by remember(newTaskViewModel, newTaskState.serverId) {
        mutableStateOf<ChatImageSource?>(null)
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LifecycleResumeEffect(newTaskViewModel) {
        onPauseOrDispose { newTaskViewModel.flushDraft() }
    }
    LaunchedEffect(newTaskState.draftNotice) {
        newTaskState.draftNotice?.let {
            noticeState.showMessage(it)
            newTaskViewModel.clearDraftNotice()
        }
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.reloadThreads()
        onPauseOrDispose {}
    }
    LifecycleResumeEffect(state.activeServerId) {
        if (features?.account == true) onRefreshRateLimits()
        onPauseOrDispose {}
    }

    LaunchedEffect(
        state.activeServerId,
        state.projects,
        newTaskState.cwd,
        newTaskState.restoring,
    ) {
        if (!newTaskState.restoring && newTaskState.cwd.isBlank() &&
            newTaskState.message.isBlank() && newTaskState.attachments.isEmpty()) {
            state.projects.firstOrNull()?.path?.let(newTaskViewModel::updateCwd)
        }
    }
    LaunchedEffect(
        state.activeServerId,
        state.models,
        newTaskState.options.model,
        newTaskState.restoring,
    ) {
        state.models.firstOrNull { it.isDefault && !it.hidden }
            ?.let(newTaskViewModel::applyDefaultModel)
    }
    LaunchedEffect(newTaskState.errorMessage) {
        newTaskState.errorMessage?.let { error ->
            noticeState.showError(error)
            newTaskViewModel.clearError()
        }
    }
    LaunchedEffect(quickPhraseState.error) {
        quickPhraseState.error?.let { error ->
            noticeState.showError(error)
            quickPhraseViewModel.clearError()
        }
    }

    NoticeScaffold(
        noticeState = noticeState,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (activeServer == null) {
                TopAppBar(
                    title = { Text("新建任务") },
                    navigationIcon = {
                        IconButton(onClick = onToggleNavigation) {
                            Icon(
                                Icons.Rounded.Menu,
                                contentDescription = if (navigationOpen) "收起导航" else "打开导航",
                            )
                        }
                    },
                )
            } else {
                ConversationFloatingHeader(
                    conversation = null,
                    newConversationTitle = if (limitedRuntime) activeServer.engine.name else "新建任务",
                    limitedRuntime = limitedRuntime,
                    permission = if (limitedRuntime) com.tapmyagent.android.domain.PermissionLabel(if (desktop?.continuation == true) "可续聊" else "只读") else newTaskState.options.permissionLabel(),
                    newConversationSubtitle = if (projectCatalog) "项目" else if (limitedRuntime) "会话" else if (newTaskState.cwd.isBlank()) "选择项目" else projectName(newTaskState.cwd),
                    rateLimitsState = rateLimitsState,
                    connectionStatus = state.connectionStatuses[activeServer.id] ?: ConnectionStatus.Disconnected,
                    onReconnect = { viewModel.reconnectServer(activeServer.id) },
                    navigationAttention = navigationAttention(state.threadAttention),
                    navigationOpen = navigationOpen,
                    onToggleNavigation = onToggleNavigation,
                    onOpenAttention = onOpenConversation,
                    actions = null,
                    onRefreshRateLimits = onRefreshRateLimits,
                    onConsumeRateLimitReset = onConsumeRateLimitReset,
                )
            }
        },
    ) { padding ->
        when {
            state.gateways.isEmpty() -> NoServers(
                modifier = Modifier.fillMaxSize().padding(padding),
                onAddServer = onAddServer,
            )

            activeServer == null -> Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text("暂无可用引擎，请在侧边栏刷新服务器")
            }

            projectCatalog -> com.tapmyagent.android.ui.projects.DesktopProjects(
                modifier = Modifier.fillMaxSize().padding(padding),
                catalog = desktop, connected = connected, failed = loadError,
                refresh = { if (connected) refresh++ else viewModel.reconnectServer(activeServer.id) },
                open = onOpenConversation,
            )
            features?.newThreads != true || !features.runtimeTools -> {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                    if (state.recentThreads.isEmpty()) item {
                        Text(if (state.isLoading) "正在同步…" else "暂无会话", Modifier.padding(20.dp))
                    }
                    items(state.recentThreads.size) { index ->
                        val thread = state.recentThreads[index]
                        androidx.compose.material3.TextButton(
                            onClick = { onOpenConversation(thread.id) }, modifier = Modifier.fillMaxWidth()
                        ) { Text(thread.title) }
                    }
                }
            }
            else -> NewTaskContent(
                limitedRuntime = limitedRuntime,
                imageLoader = imageLoader,
                onPreviewImage = { source ->
                    keyboardController?.hide()
                    focusManager.clearFocus()
                    imagePreviewSource = source
                },
                serverName = activeServer.name,
                permissionControl = {
                    PermissionControl(
                        serverName = activeServer.name,
                        selected = newTaskState.options.permissionLabel(),
                        prefs = newTaskState.permissions,
                        current = null,
                        enabled = !newTaskState.restoring && !newTaskState.isCreatingConversation && newTaskState.serverId == activeServer.id,
                        running = false,
                        apply = newTaskViewModel::selectPermission,
                    )
                },
                message = newTaskState.message,
                attachments = newTaskState.attachments,
                modelLabel = if (limitedRuntime) "默认模型" else composerModelLabel(newTaskState.options.model, null, state.models),
                cwd = newTaskState.cwd,
                projects = state.recentProjects,
                projectSelectionKey = activeServer.id,
                hasMoreProjects = state.recentNextCursor != null,
                isLoadingMoreProjects = state.isLoadingMoreRecentProjects ||
                    (!state.showArchived && state.searchTerm.isBlank() && (state.isLoading || state.isLoadingMore)),
                resources = newTaskState.inputResources,
                quickPhrases = quickPhraseState.phrases,
                connectionStatus = state.connectionStatuses[state.activeServerId]
                    ?: ConnectionStatus.Disconnected,
                isLoadingResources = newTaskState.isLoadingResources,
                isCreating = newTaskState.restoring || newTaskState.serverId != activeServer.id || newTaskState.isCreatingConversation,
                projectMenuExpanded = showProjectMenu,
                onLoadResources = newTaskViewModel::loadInputResources,
                onMessageChange = newTaskViewModel::updateMessage,
                onAddAttachment = newTaskViewModel::addAttachment,
                onRemoveAttachment = newTaskViewModel::removeAttachment,
                onInputError = newTaskViewModel::reportInputError,
                onProjectMenuExpandedChange = { showProjectMenu = it },
                onDismissProjectMenu = { showProjectMenu = false },
                onSelectProject = {
                    newTaskViewModel.updateCwd(it)
                    showProjectMenu = false
                },
                onSelectCustomPath = {
                    showProjectMenu = false
                    showCustomPathDialog = true
                },
                onLoadMoreProjects = viewModel::loadMoreRecentProjects,
                onOpenOptions = { showOptions = true },
                onAddQuickPhrase = quickPhraseViewModel::add,
                onUpdateQuickPhrase = quickPhraseViewModel::update,
                onDeleteQuickPhrase = quickPhraseViewModel::delete,
                onMoveQuickPhraseUp = quickPhraseViewModel::moveUp,
                onMoveQuickPhraseDown = quickPhraseViewModel::moveDown,
                onSend = newTaskViewModel::startConversation,
                onSendQuickPhrase = newTaskViewModel::sendQuickPhrase,
                modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            )
        }
    }

    imagePreviewSource?.let { source ->
        ChatImagePreviewDialog(
            source = source,
            imageLoader = imageLoader,
            onDismiss = { imagePreviewSource = null },
        )
    }
    if (showCustomPathDialog) {
        CustomProjectPathDialog(
            currentPath = newTaskState.cwd,
            onDismiss = { showCustomPathDialog = false },
            onConfirm = {
                newTaskViewModel.updateCwd(it)
                showCustomPathDialog = false
            },
        )
    }
    if (showOptions && !limitedRuntime) {
        ThreadOptionsSheet(
            value = newTaskState.options,
            models = state.models,
            onDismiss = { showOptions = false },
            onSave = {
                newTaskViewModel.updateOptions(it)
                showOptions = false
            },
        )
    }
}

@Composable
private fun NewTaskContent(
    limitedRuntime: Boolean,
    imageLoader: ChatImageLoader,
    onPreviewImage: (ChatImageSource) -> Unit,
    serverName: String,
    permissionControl: @Composable () -> Unit,
    message: String,
    attachments: List<DraftAttachment>,
    modelLabel: String,
    cwd: String,
    projects: List<RecentProject>,
    projectSelectionKey: String,
    hasMoreProjects: Boolean,
    isLoadingMoreProjects: Boolean,
    resources: List<FeatureEntry>,
    quickPhrases: List<QuickPhrase>,
    connectionStatus: ConnectionStatus,
    isLoadingResources: Boolean,
    isCreating: Boolean,
    projectMenuExpanded: Boolean,
    onLoadResources: (Boolean) -> Unit,
    onMessageChange: (String) -> Unit,
    onAddAttachment: (UserInputPart, String?) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onInputError: (Throwable) -> Unit,
    onProjectMenuExpandedChange: (Boolean) -> Unit,
    onDismissProjectMenu: () -> Unit,
    onSelectProject: (String) -> Unit,
    onSelectCustomPath: () -> Unit,
    onLoadMoreProjects: () -> Unit,
    onOpenOptions: () -> Unit,
    onAddQuickPhrase: (String) -> Unit,
    onUpdateQuickPhrase: (String, String) -> Unit,
    onDeleteQuickPhrase: (String) -> Unit,
    onMoveQuickPhraseUp: (String) -> Unit,
    onMoveQuickPhraseDown: (String) -> Unit,
    onSend: () -> Unit,
    onSendQuickPhrase: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var composerHeightPx by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val contentBottomPadding = with(density) { composerHeightPx.toDp() } + 16.dp
    Box(modifier) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 24.dp, top = 16.dp, end = 24.dp, bottom = contentBottomPadding),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("今天想处理什么？", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    "选择项目并描述任务",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(28.dp))
                ProjectSelector(
                    cwd = cwd,
                    projects = projects,
                    selectionKey = projectSelectionKey,
                    hasMoreProjects = hasMoreProjects,
                    isLoadingMoreProjects = isLoadingMoreProjects,
                    expanded = projectMenuExpanded,
                    enabled = !isCreating,
                    onExpandedChange = onProjectMenuExpandedChange,
                    onDismiss = onDismissProjectMenu,
                    onSelect = onSelectProject,
                    onSelectCustomPath = onSelectCustomPath,
                    onLoadMore = onLoadMoreProjects,
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .widthIn(max = 760.dp)
                .fillMaxWidth()
                .onSizeChanged { composerHeightPx = it.height }
                .navigationBarsPadding()
                .imePadding(),
        ) {
            ConversationComposer(
                limitedRuntime = limitedRuntime,
                imageLoader = imageLoader,
                onPreviewImage = onPreviewImage,
                serverId = null,
                conversationId = null,
                shellTarget = if (limitedRuntime) null else ShellCommandTarget(serverName, cwd),
                permissionControl = permissionControl,
                isRunning = false,
                message = message,
                attachments = attachments,
                modelLabel = modelLabel,
                resources = resources,
                quickPhrases = quickPhrases,
                isLoadingResources = isLoadingResources,
                isSending = isCreating,
                sendEnabled = cwd.isNotBlank() && connectionStatus is ConnectionStatus.Connected,
                placeholder = if (connectionStatus is ConnectionStatus.Connected) {
                    "描述要完成的任务……"
                } else {
                    "服务器已断开"
                },
                commands = if (limitedRuntime) NewTaskComposerCommands.filterNot { it == ComposerCommand.SHELL } else NewTaskComposerCommands,
                onLoadResources = onLoadResources,
                onAddQuickPhrase = onAddQuickPhrase,
                onUpdateQuickPhrase = onUpdateQuickPhrase,
                onDeleteQuickPhrase = onDeleteQuickPhrase,
                onMoveQuickPhraseUp = onMoveQuickPhraseUp,
                onMoveQuickPhraseDown = onMoveQuickPhraseDown,
                onMessageChange = onMessageChange,
                onAddAttachment = onAddAttachment,
                onRemoveAttachment = onRemoveAttachment,
                onInputError = onInputError,
                onOpenOptions = onOpenOptions,
                onCommand = {},
                onSend = onSend,
                onSendQuickPhrase = onSendQuickPhrase,
                onStop = null,
            )
        }
    }
}

@Composable
private fun ProjectSelector(
    cwd: String,
    projects: List<RecentProject>,
    selectionKey: String,
    hasMoreProjects: Boolean,
    isLoadingMoreProjects: Boolean,
    expanded: Boolean,
    enabled: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
    onSelectCustomPath: () -> Unit,
    onLoadMore: () -> Unit,
) {
    var visibleProjectLimit by rememberSaveable(selectionKey) {
        mutableIntStateOf(PROJECT_OPTION_PAGE_SIZE)
    }
    val hasHiddenProjects = projects.size > visibleProjectLimit
    val canLoadMoreProjects = hasHiddenProjects || hasMoreProjects

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Surface(
            modifier = Modifier
                .menuAnchor(
                    type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                    enabled = enabled,
                )
                .fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(
                        if (cwd.isBlank()) "选择项目" else projectName(cwd),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (cwd.isBlank()) "选择最近项目或输入服务端路径" else cwd,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(Icons.Rounded.ExpandMore, contentDescription = "选择项目")
            }
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismiss,
            modifier = Modifier.widthIn(min = 280.dp, max = 600.dp),
            matchAnchorWidth = false,
        ) {
            projects.take(visibleProjectLimit).forEach { project ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                project.path,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    trailingIcon = {
                        if (cwd == project.path) Icon(Icons.Rounded.Check, contentDescription = "已选择")
                    },
                    onClick = { onSelect(project.path) },
                )
            }
            if (canLoadMoreProjects) {
                DropdownMenuItem(
                    text = { Text("加载更多项目") },
                    trailingIcon = {
                        if (isLoadingMoreProjects) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                    },
                    enabled = !isLoadingMoreProjects,
                    onClick = {
                        visibleProjectLimit = nextProjectOptionLimit(
                            currentLimit = visibleProjectLimit,
                            loadedProjectCount = projects.size,
                        )
                        if (!hasHiddenProjects) onLoadMore()
                    },
                )
            }
            if (projects.isNotEmpty() || canLoadMoreProjects) HorizontalDivider()
            DropdownMenuItem(
                text = { Text("输入其他服务端路径") },
                leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                onClick = onSelectCustomPath,
            )
        }
    }
}

@Composable
private fun CustomProjectPathDialog(
    currentPath: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var path by rememberSaveable(currentPath) { mutableStateOf(currentPath) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择其他项目") },
        text = {
            OutlinedTextField(
                value = path,
                onValueChange = { path = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("服务端项目路径") },
                placeholder = { Text("/home/user/project") },
                singleLine = true,
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(path.trim()) }, enabled = path.isNotBlank()) {
                Text("选择")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ThreadOptionsSheet(
    value: ThreadOptions,
    models: List<ModelOption>,
    onDismiss: () -> Unit,
    onSave: (ThreadOptions) -> Unit,
) {
    val selectableModels = models.filterNot(ModelOption::hidden)
    var modelId by remember(value) { mutableStateOf(value.model) }
    var modelProvider by remember(value) { mutableStateOf(value.modelProvider.orEmpty()) }
    var serviceTier by remember(value) { mutableStateOf(value.serviceTier.orEmpty()) }
    var sandbox by remember(value) { mutableStateOf(value.sandboxMode) }
    var approval by remember(value) { mutableStateOf(value.approvalPolicy) }
    var approvalReviewer by remember(value) { mutableStateOf(value.approvalsReviewer) }
    var personality by remember(value) { mutableStateOf(value.personality) }
    var ephemeral by remember(value) { mutableStateOf(value.ephemeral) }
    var baseInstructions by remember(value) { mutableStateOf(value.baseInstructions.orEmpty()) }
    var developerInstructions by remember(value) { mutableStateOf(value.developerInstructions.orEmpty()) }
    var configJson by remember(value) { mutableStateOf(value.configJson.orEmpty()) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val selectedModel = selectableModels.firstOrNull { it.model == modelId }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("任务选项", style = MaterialTheme.typography.titleLarge)
            Text(
                "未修改的选项将沿用服务器默认值",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selectableModels.isNotEmpty()) {
                Text("模型", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = selectableModels,
                    selected = selectedModel,
                    label = { it.displayName },
                    onSelect = { model ->
                        modelId = model.model
                        serviceTier = model.defaultServiceTier.orEmpty()
                    },
                )
                selectedModel?.description?.takeIf(String::isNotBlank)?.let { description ->
                    Text(
                        description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider(Modifier.padding(top = 4.dp))
            TextButton(
                onClick = { showAdvanced = !showAdvanced },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (showAdvanced) "收起高级设置" else "高级设置")
            }
            if (showAdvanced) {
                OutlinedTextField(
                    value = modelId.orEmpty(),
                    onValueChange = { modelId = it.ifBlank { null } },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("模型 ID，可留空") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = modelProvider,
                    onValueChange = { modelProvider = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("模型提供方，可留空") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = serviceTier,
                    onValueChange = { serviceTier = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("服务层级，可留空") },
                    singleLine = true,
                )
                Text("沙箱", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = listOf(
                        null,
                        SandboxMode.READ_ONLY,
                        SandboxMode.WORKSPACE_WRITE,
                        SandboxMode.DANGER_FULL_ACCESS,
                    ),
                    selected = sandbox,
                    label = { it?.let { value -> stringResource(value.displayLabelRes) }
                        ?: stringResource(R.string.common_server_default) },
                    onSelect = { sandbox = it },
                )
                sandbox?.let {
                    SettingDescription(
                        stringResource(it.displayDescriptionRes),
                        critical = it == SandboxMode.DANGER_FULL_ACCESS,
                    )
                }
                Text("审批", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = listOf(null, ApprovalPolicy.UNTRUSTED, ApprovalPolicy.ON_REQUEST, ApprovalPolicy.NEVER),
                    selected = approval,
                    label = { it?.let { value -> stringResource(value.displayLabelRes) }
                        ?: stringResource(R.string.common_server_default) },
                    onSelect = { approval = it },
                )
                approval?.let { SettingDescription(stringResource(it.displayDescriptionRes)) }
                if (selectedModel?.supportsPersonality == true) {
                    Text("人格", style = MaterialTheme.typography.labelLarge)
                    OptionChipRow(
                        values = listOf(null, Personality.FRIENDLY, Personality.PRAGMATIC, Personality.NONE),
                        selected = personality,
                        label = { it?.let { value -> stringResource(value.displayLabelRes) }
                            ?: stringResource(R.string.common_server_default) },
                        onSelect = { personality = it },
                    )
                }
                Text("审批者", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = listOf<ApprovalReviewer?>(null) + ApprovalReviewer.entries,
                    selected = approvalReviewer,
                    label = { it?.let { value -> stringResource(value.displayLabelRes) }
                        ?: stringResource(R.string.common_server_default) },
                    onSelect = { approvalReviewer = it },
                )
                approvalReviewer?.let { SettingDescription(stringResource(it.displayDescriptionRes)) }
                OutlinedTextField(
                    value = baseInstructions,
                    onValueChange = { baseInstructions = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("基础指令，可留空") },
                    minLines = 2,
                )
                OutlinedTextField(
                    value = developerInstructions,
                    onValueChange = { developerInstructions = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("开发者指令，可留空") },
                    minLines = 2,
                )
                OutlinedTextField(
                    value = configJson,
                    onValueChange = { configJson = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("线程配置 JSON 对象，可留空") },
                    minLines = 3,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("临时会话，不写入磁盘", modifier = Modifier.weight(1f))
                    Switch(checked = ephemeral, onCheckedChange = { ephemeral = it })
                }
            }
            PermissionApplyButton(
                text = "保存",
                dangerous = remember(sandbox, configJson) {
                    ThreadOptions(sandboxMode = sandbox, configJson = configJson).permissionLabel().danger
                },
            ) {
                onSave(
                    ThreadOptions(
                        model = modelId,
                        modelProvider = modelProvider.ifBlank { null },
                        serviceTier = serviceTier.ifBlank { null },
                        sandboxMode = sandbox,
                        approvalPolicy = approval,
                        approvalsReviewer = approvalReviewer,
                        configJson = configJson.ifBlank { null },
                        personality = personality,
                        baseInstructions = baseInstructions.ifBlank { null },
                        developerInstructions = developerInstructions.ifBlank { null },
                        ephemeral = ephemeral,
                    ),
                )
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun NoServers(modifier: Modifier, onAddServer: () -> Unit) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Rounded.Dns, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("连接到你的 Agent", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            "配对服务器后，自动获取可用的引擎",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAddServer) { Text("添加服务器") }
    }
}
