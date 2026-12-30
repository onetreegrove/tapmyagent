@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.home

import com.tapmyagent.android.domain.EngineCapabilities
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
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
import com.tapmyagent.android.domain.InputResourceLoadResult
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.Personality
import com.tapmyagent.android.domain.ActivityProject
import com.tapmyagent.android.domain.QuickPhrase
import com.tapmyagent.android.domain.SandboxMode
import com.tapmyagent.android.domain.ThreadOptions
import com.tapmyagent.android.domain.UserInputPart
import com.tapmyagent.android.domain.projectName
import com.tapmyagent.android.ui.displayDescriptionRes
import com.tapmyagent.android.ui.displayLabelRes
import com.tapmyagent.android.ui.components.ClientVersionLabel
import com.tapmyagent.android.ui.components.NoticeHostState
import com.tapmyagent.android.ui.components.NoticeScaffold
import com.tapmyagent.android.ui.components.OptionChipRow
import com.tapmyagent.android.ui.components.SettingDescription
import com.tapmyagent.android.ui.components.navigationAttention
import com.tapmyagent.android.ui.ratelimits.RateLimitsUiState
import com.tapmyagent.android.ui.quickphrases.QuickPhraseViewModel
import com.tapmyagent.android.ui.screens.chat.ChatImageLoader
import com.tapmyagent.android.ui.screens.chat.ChatImagePreviewDialog
import com.tapmyagent.android.ui.screens.chat.ChatImageSource
import com.tapmyagent.android.ui.screens.chat.ConversationComposer
import com.tapmyagent.android.ui.screens.chat.ConversationFloatingHeader
import com.tapmyagent.android.ui.screens.chat.ShellCommandTarget
import com.tapmyagent.android.ui.screens.chat.composerModelLabel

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
    onRefreshRateLimits: (Boolean) -> Unit,
    onConsumeRateLimitReset: (String?) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val newTaskState by newTaskViewModel.state.collectAsStateWithLifecycle()
    val quickPhraseState by quickPhraseViewModel.state.collectAsStateWithLifecycle()
    val activeServer = state.activeServer
    val features = activeServer?.engine?.capabilities
    val limitedRuntime = features?.runtimeTools != true
    val currentProject = state.recentProjects.singleOrNull {
        it.path == newTaskState.cwd && it.projectId == newTaskState.projectId
    }
    var showProjectMenu by remember { mutableStateOf(false) }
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
        viewModel.reloadIfIdle()
        onPauseOrDispose {}
    }
    LifecycleResumeEffect(state.activeServerId, features?.showsQuota) {
        if (features?.showsQuota == true) onRefreshRateLimits(false)
        onPauseOrDispose {}
    }

    LaunchedEffect(
        state.activeServerId,
        state.recentProjects,
        newTaskState.cwd,
        newTaskState.restoring,
    ) {
        if (features?.newThreads == true && features.runtimeTools && !newTaskState.restoring && newTaskState.cwd.isBlank() &&
            newTaskState.message.isBlank() && newTaskState.attachments.isEmpty()) {
            val server = state.activeServerId ?: return@LaunchedEffect
            val last = viewModel.tasks.lastProject(server)
            val custom = if (last == "custom") viewModel.cache.read(server, "path") else null
            if (!custom.isNullOrBlank()) newTaskViewModel.updateCwd(custom)
            else (state.recentProjects.find { it.preferenceId == last } ?: state.recentProjects.firstOrNull())
                ?.let { newTaskViewModel.updateCwd(it.path, it.projectId) }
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
                    permission = if (limitedRuntime) com.tapmyagent.android.domain.PermissionLabel(if (features?.submit == true) "可续聊" else "只读") else newTaskState.options.permissionLabel(),
                    newConversationSubtitle = if (limitedRuntime) "会话" else if (newTaskState.cwd.isBlank()) "选择项目" else currentProject?.name ?: projectName(newTaskState.cwd),
                    rateLimitsState = rateLimitsState,
                    connectionStatus = state.connectionStatuses[activeServer.id] ?: ConnectionStatus.Disconnected,
                    onReconnect = { viewModel.reconnectServer(activeServer.id) },
                    navigationAttention = navigationAttention(state.threadAttention),
                    navigationOpen = navigationOpen,
                    onToggleNavigation = onToggleNavigation,
                    onOpenAttention = onOpenConversation,
                    actions = null,
                    desktopQuota = features?.desktopQuota == true,
                    onRefreshRateLimits = { onRefreshRateLimits(true) },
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

            features?.newThreads != true || !features.runtimeTools -> {
                com.tapmyagent.android.ui.components.ActivityBrowser(
                    state = state, viewModel = viewModel, onOpen = onOpenConversation,
                    modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp),
                )
            }
            else -> NewTaskContent(
                capabilities = features,
                onSearchProject = newTaskViewModel::searchProject,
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
                projectId = newTaskState.projectId,
                projects = state.recentProjects,
                projectSelectionKey = activeServer.id,
                draftKey = com.tapmyagent.android.domain.projectDraftKey(activeServer.id, activeServer.webSocketUrl,
                    newTaskState.cwd, newTaskState.projectId),
                quickPhrases = quickPhraseState.phrases,
                connectionStatus = state.connectionStatuses[state.activeServerId]
                    ?: ConnectionStatus.Disconnected,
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
                    viewModel.tasks.rememberProject(activeServer.id, it.preferenceId)
                    newTaskViewModel.updateCwd(it.path, it.projectId)
                    showProjectMenu = false
                },
                onSelectCustomPath = {
                    showProjectMenu = false
                    showCustomPathDialog = true
                },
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
                if (activeServer != null) viewModel.rememberPath(activeServer.id, it)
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
    capabilities: EngineCapabilities,
    onSearchProject: suspend (String) -> List<String>,
    limitedRuntime: Boolean,
    imageLoader: ChatImageLoader,
    onPreviewImage: (ChatImageSource) -> Unit,
    serverName: String,
    permissionControl: @Composable () -> Unit,
    message: String,
    attachments: List<DraftAttachment>,
    modelLabel: String,
    cwd: String,
    projectId: String?,
    projects: List<ActivityProject>,
    projectSelectionKey: String,
    draftKey: com.tapmyagent.android.domain.DraftKey,
    quickPhrases: List<QuickPhrase>,
    connectionStatus: ConnectionStatus,
    isCreating: Boolean,
    projectMenuExpanded: Boolean,
    onLoadResources: suspend (Char) -> InputResourceLoadResult,
    onMessageChange: (String) -> Unit,
    onAddAttachment: (UserInputPart, String?) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onInputError: (Throwable) -> Unit,
    onProjectMenuExpandedChange: (Boolean) -> Unit,
    onDismissProjectMenu: () -> Unit,
    onSelectProject: (ActivityProject) -> Unit,
    onSelectCustomPath: () -> Unit,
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
    var composerHeightPx by remember { mutableIntStateOf(0) }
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
                    projectId = projectId,
                    projects = projects,
                    selectionKey = projectSelectionKey,
                    expanded = projectMenuExpanded,
                    enabled = !isCreating,
                    onExpandedChange = onProjectMenuExpandedChange,
                    onDismiss = onDismissProjectMenu,
                    onSelect = onSelectProject,
                    onSelectCustomPath = onSelectCustomPath,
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
                draftKey = draftKey, project = cwd,
                shellTarget = if (!capabilities.shell) null else ShellCommandTarget(serverName, cwd),
                permissionControl = permissionControl,
                isRunning = false,
                message = message,
                attachments = attachments,
                modelLabel = modelLabel,
                quickPhrases = quickPhrases,
                isSending = isCreating,
                sendEnabled = cwd.isNotBlank() && connectionStatus is ConnectionStatus.Connected,
                placeholder = if (connectionStatus is ConnectionStatus.Connected) {
                    "描述要完成的任务……"
                } else {
                    "服务器已断开"
                },
                commands = emptyList(),
                capabilities = capabilities,
                onSearchProject = onSearchProject,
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
    projectId: String?,
    projects: List<ActivityProject>,
    selectionKey: String,
    expanded: Boolean,
    enabled: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSelect: (ActivityProject) -> Unit,
    onSelectCustomPath: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { com.tapmyagent.android.data.local.TaskPreferences(context) }
    var favorites by remember(selectionKey) { mutableStateOf(prefs.favorites(selectionKey)) }
    var term by remember(expanded) { mutableStateOf("") }
    val selected = projects.singleOrNull { it.path == cwd && it.projectId == projectId }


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
                        if (cwd.isBlank()) "选择项目" else selected?.name ?: projectName(cwd),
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
    }
    if (expanded) androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp).imePadding()) {
            OutlinedTextField(term, { term = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("搜索项目名称或完整路径") })
            TextButton(onClick = onSelectCustomPath) { Text("输入自定义路径") }
            val matches = projects.filter { p ->
                (listOf(p.name, p.path) + p.folders).any { it.contains(term.trim(), ignoreCase = true) }
            }
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 480.dp)) {
                for (starred in listOf(true, false)) {
                    val options = matches.filter { (it.preferenceId in favorites) == starred }
                    if (options.isNotEmpty()) item { Text(if (starred) "收藏" else "最近使用", style = MaterialTheme.typography.labelMedium) }
                    items(options.size, key = { options[it].key }) { index ->
                        val project = options[index]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable { onSelect(project) }.padding(vertical = 12.dp)) {
                                Text(project.name, style = MaterialTheme.typography.titleSmall)
                                Text((listOf(project.path) + project.folders).distinct().joinToString("\n"),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton({
                                favorites = if (starred) favorites - project.preferenceId else favorites + project.preferenceId
                                prefs.favorites(selectionKey, favorites)
                            }) { Text(if (starred) "取消收藏" else "收藏") }
                        }
                    }
                }
                if (matches.isEmpty()) item { Text("没有匹配的项目", Modifier.padding(16.dp)) }
            }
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
        ClientVersionLabel(Modifier.padding(top = 12.dp))
    }
}
