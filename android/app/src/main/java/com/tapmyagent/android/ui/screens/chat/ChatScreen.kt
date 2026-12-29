@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.tapmyagent.android.domain.recentAsyncQuestion
import com.tapmyagent.android.domain.publicText
import com.tapmyagent.android.domain.PermissionLabel
import com.tapmyagent.android.domain.permissionLabel
import com.tapmyagent.android.ui.components.PermissionControl
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.desktopTaskRunning
import com.tapmyagent.android.domain.UserFacingError
import com.tapmyagent.android.ui.components.NavigationAttention
import com.tapmyagent.android.ui.components.NoticeHostState
import com.tapmyagent.android.ui.components.NoticeScaffold
import com.tapmyagent.android.ui.quickphrases.QuickPhraseViewModel
import com.tapmyagent.android.ui.ratelimits.RateLimitsUiState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max

private const val CHAT_LIST_END_KEY = "chat-list-end"
private const val CHAT_HISTORY_PAGING_KEY = "chat-history-paging"
private const val HISTORY_LOAD_THRESHOLD_ITEMS = 2
private val ChatMaxAnimatedStep = 64.dp
private val ChatHazeFadeHeight = 32.dp
private val ChatHazeBlurRadius = 22.dp
private val ChatHeaderContentSpacing = 48.dp
private val ChatComposerOverlayMinHeight = 116.dp
private val ChatComposerMaxWidth = 760.dp

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    targetTurn: String? = null, targetItem: String? = null, contentVisible: Boolean = true,
    noticeState: NoticeHostState,
    quickPhraseViewModel: QuickPhraseViewModel,
    initialAnnouncement: String?,
    focusRequest: Boolean,
    rateLimitsState: RateLimitsUiState,
    navigationAttention: NavigationAttention?,
    navigationOpen: Boolean,
    onToggleNavigation: () -> Unit,
    onNewTask: (String) -> Unit,
    onReconnect: () -> Unit,
    onOpenConversation: (String, String?) -> Unit,
    onOpenRelatedConversation: (String) -> Unit,
    onRefreshRateLimits: (Boolean) -> Unit,
    onConsumeRateLimitReset: (String?) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val quickPhraseState by quickPhraseViewModel.state.collectAsStateWithLifecycle()
    val conversation = state.conversation
    val models = (state.modelListState as? ModelListState.Ready)?.models.orEmpty()
    val conversationRows = remember(conversation?.history?.turns) {
        buildConversationRows(conversation?.history?.turns.orEmpty())
    }
    val forkTurns = remember(conversation?.history?.turns, conversation?.activeTurnId) {
        buildForkTurns(
            turns = conversation?.history?.turns.orEmpty(),
            activeTurnId = conversation?.activeTurnId,
        )
    }
    val forkTurnsById = remember(forkTurns) { forkTurns.associateBy(ForkTurn::turnId) }
    val hazeState = rememberHazeState()
    val scrollScope = rememberCoroutineScope()
    var bottomControlsHeightPx by remember { mutableStateOf<Int?>(null) }
    var dialog by remember { mutableStateOf<ChatDialog?>(null) }
    var showTurnOptions by remember { mutableStateOf(false) }
    val capabilities = com.tapmyagent.android.ui.LocalEngine.current
    val limitedRuntime = !capabilities.runtimeTools
    val desktopMessages = if (capabilities.receipts) viewModel.outbox.messages.collectAsStateWithLifecycle().value else emptyList()
    val desktopEditable = capabilities.receipts && !state.fromCache && conversation?.desktopQueue == true &&
        (capabilities.submit || desktopMessages.isNotEmpty()) && !state.receiptPending
    val desktopWillQueue = conversation?.isRunning == true || desktopMessages.isNotEmpty()
    var showDesktopDetails by remember(viewModel) { mutableStateOf(false) }
    var showDesktopModel by remember(viewModel) { mutableStateOf(false) }
    val currentPermission = if (limitedRuntime) PermissionLabel(when {
        conversation?.desktopTaskRunning == true -> "桌面运行中"
        conversation?.isRunning == true -> "同步中"
        capabilities.submit && conversation?.inputRevision != null -> "可续聊"
        else -> "只读"
    }) else remember(conversation?.threadId, conversation?.sandbox, conversation?.approvalPolicy,
        conversation?.approvalsReviewer, conversation?.lockedSnapshotAt) { conversation?.permissionLabel() }
    var activeRequestKey by rememberSaveable(conversation?.threadId) { mutableStateOf<String?>(null) }
    var shownNoticeId by rememberSaveable(conversation?.threadId) { mutableStateOf<String?>(null) }
    var initialAnnouncementShown by rememberSaveable(initialAnnouncement) { mutableStateOf(false) }
    var activityDetailsTurnId by rememberSaveable(conversation?.threadId) { mutableStateOf<String?>(null) }
    var remoteFileTarget by remember(conversation?.threadId) { mutableStateOf<RemoteFileTarget?>(null) }
    var imagePreviewSource by remember(viewModel) { mutableStateOf<ChatImageSource?>(null) }
    val imageLoader = LocalChatImageLoader.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val previewImage: (ChatImageSource) -> Unit = { source ->
        keyboardController?.hide()
        focusManager.clearFocus()
        imagePreviewSource = source
    }
    val activeRequest = conversation?.pendingRequests?.firstOrNull { it.requestKey == activeRequestKey }
    val density = LocalDensity.current
    val showLinkError: (String) -> Unit = { message ->
        noticeState.showError(UserFacingError(message))
    }
    val openRemotePath: (String) -> Unit = { path ->
        val target = resolveRemotePath(path)
        if (target == null) showLinkError("无法解析服务端文件路径：$path") else remoteFileTarget = target
    }

    LifecycleResumeEffect(viewModel, capabilities.showsQuota) {
        if (capabilities.showsQuota) onRefreshRateLimits(false)
        onPauseOrDispose {}
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.resumeConversation()
        onPauseOrDispose {
            viewModel.pauseConversation()
            viewModel.flushDraft()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ChatEvent.OpenConversation -> {
                    dialog = null
                    onOpenConversation(event.threadId, event.announcement)
                }
            }
        }
    }
    LaunchedEffect(initialAnnouncement, initialAnnouncementShown) {
        val announcement = initialAnnouncement ?: return@LaunchedEffect
        if (initialAnnouncementShown) return@LaunchedEffect
        initialAnnouncementShown = true
        noticeState.showMessage(announcement)
    }
    LaunchedEffect(state.screenError, conversation?.errorMessage) {
        val error = state.screenError ?: conversation?.errorMessage
        if (error != null) {
            noticeState.showError(error)
            viewModel.clearError()
        }
    }
    LaunchedEffect(state.queueFeedback) {
        state.queueFeedback?.let {
            noticeState.showMessage(it)
            viewModel.clearQueueFeedback()
        }
    }
    LaunchedEffect(conversation?.notices?.lastOrNull()?.id) {
        val notice = conversation?.notices?.lastOrNull() ?: return@LaunchedEffect
        if (notice.id == shownNoticeId) return@LaunchedEffect
        shownNoticeId = notice.id
        if (conversation.errorMessage?.technicalDetails != notice.technicalDetails ||
            conversation.errorMessage?.summary != notice.message
        ) {
            noticeState.showMessage(notice.message, notice.technicalDetails)
        }
    }
    LaunchedEffect(quickPhraseState.error) {
        quickPhraseState.error?.let { error ->
            noticeState.showError(error)
            quickPhraseViewModel.clearError()
        }
    }
    var focusPending by rememberSaveable(focusRequest) { mutableStateOf(focusRequest) }
    LaunchedEffect(focusPending, conversation?.needsSync, conversation?.pendingRequests?.firstOrNull()?.requestKey) {
        if (focusPending && conversation != null && !conversation.needsSync && !conversation.isViewOnly) {
            // Pending requests can be replayed after the initial snapshot. Never answer them here.
            val first = conversation.pendingRequests.firstOrNull()
            if (first != null) activeRequestKey = first.requestKey else kotlinx.coroutines.delay(3500)
            focusPending = false
        }
    }
    LaunchedEffect(conversation?.pendingRequests?.map { it.requestKey }) {
        if (activeRequestKey != null && activeRequest == null) {
            activeRequestKey = conversation?.pendingRequests?.firstOrNull()?.requestKey
        }
    }
    val bottomSystemPadding = maxOf(
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
        WindowInsets.ime.asPaddingValues().calculateBottomPadding(),
    )
    val bottomControlsHeight = with(density) { (bottomControlsHeightPx ?: 0).toDp() }
    val topContentPadding = ChatHeaderContentSpacing
    val bottomContentPadding = if (conversation == null) {
        bottomSystemPadding + 16.dp
    } else {
        chatBottomContentPadding(
            bottomControlsHeight = bottomControlsHeight,
            bottomSystemPadding = bottomSystemPadding,
        )
    }
    val topHazeHeight = ChatHazeFadeHeight
    val bottomHazeHeight = bottomControlsHeight + bottomSystemPadding + ChatHazeFadeHeight
    val hazeBackgroundColor = MaterialTheme.colorScheme.background
    val hazeStyle = remember(hazeBackgroundColor) {
        HazeStyle(
            backgroundColor = hazeBackgroundColor,
            tint = HazeTint(hazeBackgroundColor.copy(alpha = 0.50f)),
            blurRadius = ChatHazeBlurRadius,
            noiseFactor = 0f,
        )
    }
    val topHazeMask = remember(density) {
        val fadeHeightPx = with(density) { ChatHazeFadeHeight.toPx() }
        Brush.verticalGradient(
            colors = listOf(Color.Black, Color.Transparent),
            startY = 0f,
            endY = fadeHeightPx,
        )
    }
    val bottomHazeMask = remember(density) {
        Brush.verticalGradient(
            colors = listOf(Color.Transparent, Color.Black),
            endY = with(density) { ChatHazeFadeHeight.toPx() },
        )
    }
    val maxAnimatedStepPx = with(density) { ChatMaxAnimatedStep.roundToPx() }
    val history = conversation?.history
    val historyPaging = history?.takeIf {
        it.olderTurnsCursor != null || it.isLoadingOlderTurns || it.olderTurnsError != null
    }
    val initialPosition = remember(viewModel, conversationRows.isNotEmpty(), targetTurn, targetItem) {
        val anchor = conversation?.let { viewModel.tasks.anchor(it.serverId, it.threadId) }
        val index = findMessage(conversationRows, targetTurn, targetItem, anchor)
        if (index < 0) null else (index + if (historyPaging != null) 1 else 0) to
            (if (targetTurn != null) 0 else anchor?.substringBefore(':')?.toIntOrNull() ?: 0)
    }
    val pagingController = rememberChatPagingController(
        initialPosition = initialPosition,
        serverId = conversation?.serverId,
        conversationId = conversation?.threadId,
        isRunning = conversation?.isRunning == true,
        rowCount = conversationRows.size,
        hasHistoryPaging = historyPaging != null,
        maxAnimatedStepPx = maxAnimatedStepPx,
    )
    val reading = remember(viewModel, targetTurn, targetItem) { ReadingTools() }
    val canQuote = conversation != null && !state.isSendingDraft && !state.receiptPending &&
        (capabilities.submit || capabilities.runtimeTools) && (state.fromCache || !conversation.isViewOnly)
    val quote: (String) -> Unit = { text ->
        val prefix = state.draft.message.let { if (it.isBlank()) "" else it + "\n" }
        viewModel.updateDraftMessage(prefix + text.lines().joinToString("\n") { "> " + it } + "\n\n")
        reading.quote = null
    }
    val turns = remember(history?.turns) { history?.turns.orEmpty().associateBy { it.id } }
    if (conversation != null) ReadingEffects(reading, viewModel, conversation, conversationRows,
        pagingController, historyPaging != null, !state.fromCache, contentVisible && dialog == null &&
            activityDetailsTurnId == null && activeRequest == null && imagePreviewSource == null, targetTurn, targetItem)
    val showMessages = pagingController.openingPage == null
    LaunchedEffect(reading.menu, reading.directory) {
        if (reading.menu != null || reading.directory) pagingController.stopFollowing()
    }
    val listEndHeight = 1.dp
    LaunchedEffect(
        conversation?.threadId,
        history?.olderTurnsCursor,
        history?.olderTurnsError,
        pagingController.listState,
    ) {
        if (history?.olderTurnsCursor == null || history.olderTurnsError != null) return@LaunchedEffect
        snapshotFlow {
            pagingController.listState.isScrollInProgress to
                pagingController.listState.firstVisibleItemIndex
        }.collect { (isScrolling, firstVisibleItemIndex) ->
            if (isScrolling && firstVisibleItemIndex <= HISTORY_LOAD_THRESHOLD_ITEMS) {
                viewModel.loadOlderTurns()
            }
        }
    }

    NoticeScaffold(
        noticeState = noticeState,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            ConversationFloatingHeader(
                conversation = conversation,
                newConversationTitle = null,
                limitedRuntime = limitedRuntime,
                permission = currentPermission,
                newConversationSubtitle = null,
                rateLimitsState = rateLimitsState,
                connectionStatus = state.connectionStatus,
                onReconnect = {
                    if (conversation == null || state.fromCache) viewModel.resumeConversation(reconnect = true) else onReconnect()
                },
                navigationAttention = navigationAttention,
                navigationOpen = navigationOpen,
                onToggleNavigation = onToggleNavigation,
                onOpenAttention = { onOpenConversation(it, null) },
                onDirectory = conversation?.let { { reading.directory = true } },
                actions = if (state.fromCache) null else ConversationHeaderActions(
                    onNewTask = { conversation?.let { onNewTask(it.cwd) } },
                    onRename = { dialog = ChatDialog.Rename },
                    onFork = { dialog = ChatDialog.Fork },
                    onOpenGoal = { dialog = ChatDialog.Goal },
                ),
                desktopQuota = capabilities.desktopQuota,
                quotaModel = state.draft.options.model ?: conversation?.desktopModel,
                onRefreshRateLimits = { onRefreshRateLimits(true) },
                onConsumeRateLimitReset = onConsumeRateLimitReset,
                shadowElevation = 1.dp,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            when {
                // Measure the overlaid composer before laying out the last page.
                state.isLoading || (conversation != null && bottomControlsHeightPx == null) -> Unit
                conversation == null -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("无法打开会话")
                        TextButton(onClick = { viewModel.resumeConversation(reconnect = true) }) {
                            Text("重新连接并打开会话")
                        }
                    }
                }

                else -> CompositionLocalProvider(LocalChatOpeningPage provides pagingController.openingPage) {
                    LazyColumn(
                        state = pagingController.listState,
                        userScrollEnabled = showMessages,
                        modifier = Modifier
                            .fillMaxSize()
                            .drawWithContent { if (showMessages) drawContent() }
                            .hazeSource(hazeState)
                            .nestedScroll(pagingController.userScrollConnection),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            top = topContentPadding,
                            end = 16.dp,
                            bottom = bottomContentPadding,
                        ),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        if (historyPaging != null) {
                            item(CHAT_HISTORY_PAGING_KEY) {
                                HistoryPagingControl(
                                    isLoading = historyPaging.isLoadingOlderTurns,
                                    error = historyPaging.olderTurnsError,
                                    onLoad = viewModel::loadOlderTurns,
                                    onRetry = viewModel::retryOlderTurns,
                                )
                            }
                        }
                        itemsIndexed(conversationRows, key = { _, row -> row.key }) { index, row ->
                            Column(Modifier.background(if (reading.selected == row.key) MaterialTheme.colorScheme.secondaryContainer
                                else Color.Transparent).pointerInput(pagingController.listState, row.key) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    if (awaitLongPressOrCancellation(down.id) != null) {
                                        pagingController.stopFollowing()
                                        reading.quote = (row as? ConversationRow.Item)?.item?.publicText()
                                    }
                                }
                            }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (reading.unread == row.turnId && conversationRows.getOrNull(index - 1)?.turnId != row.turnId)
                                    Text("—— 以下是未读消息 ——", style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary)
                                when (row) {
                                    is ConversationRow.Item -> ConversationItemView(
                                        item = row.item,
                                        imageLoader = imageLoader,
                                        onPreviewImage = previewImage,
                                        serverName = conversation.serverName,
                                        cwd = conversation.cwd,
                                        onOpenRemoteFile = { remoteFileTarget = it },
                                        onLinkError = showLinkError,
                                        shellCommandDisabled = conversation.isRunning || conversation.isViewOnly ||
                                            state.connectionStatus !is ConnectionStatus.Connected,
                                        onRunShellCommand = viewModel::runShellCommand,
                                        asyncReplyEnabled = !conversation.isViewOnly && !state.isSendingDraft &&
                                            state.connectionStatus is ConnectionStatus.Connected,
                                        onAsyncReply = viewModel::replyToAsyncQuestion,
                                    )
                                    is ConversationRow.TurnActivity -> {
                                        val turn = turns[row.turnId]
                                        val desktop = conversation.takeIf { limitedRuntime }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.weight(1f)) {
                                                if (!state.fromCache) TurnActivityCard(activityLabel(turn, desktop)) {
                                                    activityDetailsTurnId = row.turnId
                                                } else Text("缓存记录", style = MaterialTheme.typography.labelSmall)
                                            }
                                            if (turn != null) TurnMenu(reading, turn, onQuote = quote.takeIf { canQuote },
                                                onFork = if (!state.fromCache && capabilities.newThreads &&
                                                forkTurnsById.containsKey(row.turnId) && state.forkRequest == null)
                                                ({ viewModel.fork(row.turnId) }) else null)
                                        }
                                    }
                                }
                            }
                        }
                        item(CHAT_LIST_END_KEY) {
                            Spacer(Modifier.height(listEndHeight))
                        }
                    }
                }
            }

            if (state.isLoading || (conversation != null && !showMessages)) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }

            if (conversation != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(topHazeHeight)
                        .hazeEffect(state = hazeState, style = hazeStyle) {
                            mask = topHazeMask
                        },
                )
            }

            if (conversation != null && (bottomControlsHeightPx ?: 0) > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(bottomHazeHeight)
                        .hazeEffect(state = hazeState, style = hazeStyle) {
                            mask = bottomHazeMask
                        },
                )
            }

            if (conversation != null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(
                        Modifier
                            .widthIn(max = ChatComposerMaxWidth)
                            .fillMaxWidth()
                            .onSizeChanged { bottomControlsHeightPx = it.height },
                    ) {
                        if (!state.fromCache && conversation.needsSync && state.connectionStatus is ConnectionStatus.Connected) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (conversation.errorMessage != null) "会话未同步" else "正在同步会话…",
                                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = viewModel::retryWriter, enabled = !state.retryingWriter) {
                                    Text("重试同步")
                                }
                            }
                        }
                        if (!conversation.needsSync) conversation.pendingRequests.firstOrNull()?.let { request ->
                            PendingRequestBanner(
                                request = request,
                                requestCount = conversation.pendingRequests.size,
                                onClick = { activeRequestKey = request.requestKey },
                            )
                        }
                        conversation.parentThreadId?.let { parentThreadId ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (conversation.isViewOnly) "子代理由父会话控制" else "子代理会话",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = { onOpenRelatedConversation(parentThreadId) }) {
                                    Text("返回父会话")
                                }
                            }
                        }
                        if (capabilities.desktopDetails && !state.fromCache && !desktopEditable) {
                            DesktopBar(conversation, state.receiptPending) { showDesktopDetails = true }
                        }
                        if (state.fromCache) {
                            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("离线缓存 · 仅显示近期文字", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton({ viewModel.resumeConversation(reconnect = true) }) { Text("重新同步") }
                            }
                            if (state.receiptPending) {
                                Text("恢复连接后将自动确认上次发送", Modifier.padding(horizontal = 16.dp),
                                    style = MaterialTheme.typography.bodySmall)
                            } else if (capabilities.submit || capabilities.runtimeTools) {
                                val editor = com.tapmyagent.android.ui.components.rememberDraftEditor(viewModel.draftKey, state.draft.message)
                                androidx.compose.material3.OutlinedTextField(
                                    editor.value, { editor.edit(it); viewModel.updateDraftMessage(it.text) },
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp), maxLines = 4,
                                    placeholder = { Text("编辑草稿，同步后可发送") })
                            }
                        } else if (conversation.lockedSnapshotAt != null) {
                            LockedConversationPanel(
                                refreshedAt = conversation.lockedSnapshotAt,
                                retrying = state.retryingWriter,
                                onRetry = viewModel::retryWriter,
                                onFork = { dialog = ChatDialog.Fork },
                            )
                        } else if (desktopEditable) {
                            if (capabilities.desktopControl) {
                                DesktopLiveBar(state, viewModel::controlDesktop)
                            }
                            DesktopQueue(viewModel, conversation, desktopMessages)
                        } else if (!state.receiptPending && (conversation.isViewOnly || limitedRuntime) && conversation.parentThreadId == null) {
                            Text(
                                if (limitedRuntime && conversation.desktopTaskRunning) "桌面正在运行，请在服务端处理审批或停止任务"
                                else if (limitedRuntime) "当前仅可查看 · 请检查操作权限和会话状态" else "此会话当前仅可查看",
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (conversation.lockedSnapshotAt == null) ConversationAccessoryPanels(
                            conversation = if (conversation.goalLoaded) conversation else conversation.copy(goal = state.goal),
                            state = state,
                            onRetrySubAgents = viewModel::refreshSubAgents,
                            onRetryQueue = viewModel::refreshRuntimeQueue,
                            onOpenConversation = onOpenRelatedConversation,
                            onTerminateCommand = viewModel::terminateBackgroundCommand,
                            onWithdrawQueue = viewModel::withdrawQueuedInput,
                            onLocateQuestion = {
                                val question = conversation.history.recentAsyncQuestion()
                                val index = conversationRows.indexOfFirst { row ->
                                    row is ConversationRow.Item && row.item.id == question?.id && row.turnId == question.turnId
                                }
                                if (index >= 0) scrollScope.launch {
                                    pagingController.locateItem(index + if (historyPaging != null) 1 else 0)
                                }
                            },
                        )
                        if (desktopEditable || (!conversation.isViewOnly && capabilities.runtimeTools)) {
                            ConversationComposer(
                                limitedRuntime = limitedRuntime,
                                onDesktopSuggest = viewModel::desktopSuggestions,
                                imageLoader = imageLoader,
                                onPreviewImage = previewImage,
                                draftKey = viewModel.draftKey, project = conversation.cwd,
                                shellTarget = if (!capabilities.shell) null else ShellCommandTarget(conversation.serverName, conversation.cwd),
                                permissionControl = {
                                    if (desktopEditable) {
                                        TextButton(onClick = { showDesktopDetails = true }) {
                                            Text(conversation.desktopDetailsLabel, maxLines = 1)
                                        }
                                    } else PermissionControl(
                                        serverName = conversation.serverName,
                                        selected = state.draft.options.permissionLabel(),
                                        current = currentPermission,
                                        historyKey = conversation.serverId to conversation.threadId,
                                        prefs = state.permissions,
                                        enabled = !state.isSendingDraft && !conversation.needsSync && state.queueOperationId == null,
                                        running = conversation.isRunning || conversation.activeTurnId != null,
                                        apply = viewModel::selectPermission,
                                    )
                                },
                                isRunning = !limitedRuntime && conversation.isRunning,
                                message = state.draft.message,
                                attachments = state.draft.attachments,
                                modelLabel = if (desktopEditable) state.draft.options.model ?: "桌面默认模型" else composerModelLabel(
                                    model = state.draft.options.model,
                                    reasoningEffort = state.draft.options.reasoningEffort,
                                    models = models,
                                ),
                                quickPhrases = quickPhraseState.phrases,
                                isSending = state.isSendingDraft,
                                onQueue = if (limitedRuntime) null else viewModel::queueDraft,
                                onPreparingAttachmentChange = viewModel::setPreparingAttachment,
                                sendEnabled = state.connectionStatus is ConnectionStatus.Connected && !conversation.needsSync &&
                                    (!desktopEditable || capabilities.submit && (desktopWillQueue || conversation.inputRevision != null)),
                                placeholder = when {
                                    state.connectionStatus !is ConnectionStatus.Connected -> "服务器已断开，可继续编辑"
                                    conversation.needsSync -> "同步后可发送"
                                    desktopEditable -> conversation.desktopInputHint(desktopMessages)
                                    conversation.isRunning -> "继续对话"
                                    limitedRuntime -> "发送消息"
                                    else -> "向 Codex 发送消息"
                                },
                                commands = composerCommands(capabilities),
                                capabilities = capabilities,
                                onSearchProject = viewModel::searchProject,
                                onLoadResources = viewModel::loadInputResources,
                                onAddQuickPhrase = quickPhraseViewModel::add,
                                onUpdateQuickPhrase = quickPhraseViewModel::update,
                                onDeleteQuickPhrase = quickPhraseViewModel::delete,
                                onMoveQuickPhraseUp = quickPhraseViewModel::moveUp,
                                onMoveQuickPhraseDown = quickPhraseViewModel::moveDown,
                                onMessageChange = viewModel::updateDraftMessage,
                                onAddAttachment = viewModel::addDraftAttachment,
                                onRemoveAttachment = viewModel::removeDraftAttachment,
                                onInputError = viewModel::reportInputError,
                                onOpenOptions = {
                                    if (capabilities.modelSelection) viewModel.loadModels()
                                    if (desktopEditable) showDesktopModel = true else showTurnOptions = true
                                },
                                onCommand = { command ->
                                    when (command) {
                                        ComposerCommand.GOAL -> dialog = ChatDialog.Goal
                                        ComposerCommand.REVIEW -> dialog = ChatDialog.Review
                                        ComposerCommand.COMPACT -> viewModel.compact()
                                    }
                                },
                                onSend = {
                                    pagingController.onSubmission()
                                    if (desktopEditable) viewModel.sendDesktop() else viewModel.sendDraft()
                                },
                                onSendQuickPhrase = { content ->
                                    pagingController.onSubmission()
                                    if (desktopEditable) viewModel.sendDesktop(content) else viewModel.sendQuickPhrase(content)
                                },
                                onStop = viewModel::interrupt,
                            )
                        }
                    }
                }
            }

            if (reading.locating) androidx.compose.material3.FilledTonalButton(
                { reading.cancelLocate = true }, Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
            ) { Text("正在定位历史消息 · 取消") }
            androidx.compose.animation.AnimatedVisibility(
                visible = conversation != null && pagingController.showReturnToOutput,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = bottomContentPadding + 8.dp),
                enter = fadeIn(tween(160)) +
                    scaleIn(tween(160), initialScale = 0.85f),
                exit = fadeOut(tween(100)) +
                    scaleOut(tween(100), targetScale = 0.9f),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                if (canQuote && reading.quote != null) androidx.compose.material3.FilledTonalButton(
                    { reading.quote?.let(quote) }) { Text("引用此消息") }
                else reading.previous?.let { previous ->
                    androidx.compose.material3.FilledTonalButton({
                        val index = conversationRows.indexOfFirst { it.key == previous.first }
                        if (index >= 0) scrollScope.launch {
                            pagingController.listState.scrollToItem(index + if (historyPaging != null) 1 else 0, previous.second)
                        }
                        reading.previous = null
                        reading.selected = null
                    }) { Text("返回原处") }
                }
                if (reading.newOutput) androidx.compose.material3.FilledTonalButton({ reading.quote = null; reading.previous = null; reading.selected = null; pagingController.returnToOutput() }) { Text("有新回复 ↓") }
                else SmallFloatingActionButton(
                    modifier = Modifier.size(46.dp),
                    shape = CircleShape,
                    onClick = { reading.quote = null; reading.previous = null; reading.selected = null; pagingController.returnToOutput() },
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "回到当前输出")
                }
                }
            }
        }
    }

    when (dialog) {
        ChatDialog.Rename -> RenameConversationDialog(
            title = conversation?.title.orEmpty(),
            onDismiss = { dialog = null },
            onRename = {
                viewModel.rename(it)
                dialog = null
            },
        )

        ChatDialog.Fork -> ForkConversationSheet(
            turns = forkTurns,
            isRunning = conversation?.isRunning == true,
            forkRequest = state.forkRequest,
            onDismiss = { dialog = null },
            onFork = { lastTurnId ->
                viewModel.fork(lastTurnId)
                dialog = null
            },
        )

        ChatDialog.Review -> ReviewDialog(
            onDismiss = { dialog = null },
            onSubmit = { target, delivery ->
                viewModel.review(target, delivery)
                dialog = null
            },
        )

        ChatDialog.Goal -> GoalDialog(
            goal = state.goal,
            onDismiss = { dialog = null },
            onSave = { objective, status, budget ->
                viewModel.setGoal(objective, status, budget)
                dialog = null
            },
            onClear = {
                viewModel.clearGoal()
                dialog = null
            },
        )

        null -> Unit
    }

    conversation?.history?.turns?.firstOrNull { it.id == activityDetailsTurnId }?.let { turn ->
        val details = activityDetailsContent(turn, conversation.activeTurnId)
        val answerIndex = finalAnswerRowIndex(conversationRows, turn.id)
        LifecycleResumeEffect(viewModel, turn.id, turn.detailsState) {
            viewModel.loadTurnDetails(turn.id)
            onPauseOrDispose { }
        }
        ActivityDetailsSheet(
            turnId = turn.id,
            turnStatus = turn.status,
            turnError = turn.error,
            detailsState = turn.detailsState,
            items = details.items,
            isSealed = details.isSealed,
            activeItemKeys = conversation.activeItemKeys,
            activeActions = if (turn.id != conversation.activeTurnId) {
                null
            } else {
                ActivityDetailsActions(
                    isRunning = conversation.isRunning && !conversation.isViewOnly,
                    pendingRequest = conversation.pendingRequests.firstOrNull(),
                    pendingRequestCount = conversation.pendingRequests.size,
                    onStop = viewModel::interrupt,
                    onOpenPendingRequest = { activeRequestKey = it },
                )
            },
            cwd = conversation.cwd,
            onOpenRemoteFile = { remoteFileTarget = it },
            onLinkError = showLinkError,
            onOpenRemotePath = openRemotePath,
            onOpenConversation = { threadId ->
                activityDetailsTurnId = null
                onOpenRelatedConversation(threadId)
            },
            onRetry = { viewModel.retryTurnDetails(turn.id) },
            onViewAnswer = answerIndex?.let { index ->
                {
                    activityDetailsTurnId = null
                    scrollScope.launch {
                        pagingController.locateItem(index + if (historyPaging != null) 1 else 0)
                    }
                    Unit
                }
            },
            onDismiss = { activityDetailsTurnId = null },
        )
    }

    activeRequest?.let { request ->
        val pendingRequests = conversation.pendingRequests
        val requestIndex = pendingRequests.indexOfFirst { it.requestKey == request.requestKey }.coerceAtLeast(0)
        ModalBottomSheet(
            onDismissRequest = { activeRequestKey = null },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "待处理 ${requestIndex + 1}/${pendingRequests.size}",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(
                        onClick = { activeRequestKey = pendingRequests[requestIndex - 1].requestKey },
                        enabled = requestIndex > 0,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "上一项")
                    }
                    IconButton(
                        onClick = { activeRequestKey = pendingRequests[requestIndex + 1].requestKey },
                        enabled = requestIndex < pendingRequests.lastIndex,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "下一项")
                    }
                }
                Box(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                ) {
                    Column {
                        PendingRequestCard(
                            request = request,
                            cwd = conversation.cwd,
                            onOpenRemoteFile = { remoteFileTarget = it },
                            onLinkError = showLinkError,
                            onApproval = viewModel::respondToApproval,
                            onQuestions = viewModel::respondToQuestions,
                            onMcp = viewModel::respondToMcpElicitation,
                            onPermissions = viewModel::respondToPermissions,
                        )
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }
    imagePreviewSource?.let { source ->
        ChatImagePreviewDialog(
            source = source,
            imageLoader = imageLoader,
            onDismiss = { imagePreviewSource = null },
        )
    }
    if (showDesktopDetails && conversation != null) DesktopDetails(
        viewModel, capabilities.desktopAutomations, capabilities.desktopControl, { showDesktopDetails = false },
        { showDesktopDetails = false; onOpenRelatedConversation(it) },
        { showDesktopDetails = false; remoteFileTarget = RemoteFileTarget(it) },
    )
    if (showDesktopModel && capabilities.desktopModels) DesktopModelDialog(state.draft.options.model, { showDesktopModel = false }) {
        viewModel.updateDraftOptions(state.draft.options.copy(model = it))
        showDesktopModel = false
    }
    remoteFileTarget?.let { target ->
        RemoteFileSheet(
            target = target,
            serverName = conversation?.serverName.orEmpty(),
            onDismiss = { remoteFileTarget = null },
            getMetadata = viewModel::getRemoteFileMetadata,
            readPreview = viewModel::readRemoteFilePreview,
            downloadFile = viewModel::downloadRemoteFile,
            onOpenRemoteFile = { remoteFileTarget = it },
            onLinkError = showLinkError,
            onSaved = { fileName ->
                remoteFileTarget = null
                noticeState.showMessage("已保存 $fileName")
            },
        )
    }
    if (capabilities.modelSelection && showTurnOptions) {
        TurnOptionsSheet(
            value = state.draft.options,
            currentDanger = currentPermission?.danger == true,
            modelListState = state.modelListState,
            onDismiss = { showTurnOptions = false },
            onRetryModels = { viewModel.loadModels(forceRefresh = true) },
            onSave = {
                viewModel.updateDraftOptions(it)
                showTurnOptions = false
            },
        )
    }
}

@Composable
private fun LockedConversationPanel(
    refreshedAt: Long,
    retrying: Boolean,
    onRetry: () -> Unit,
    onFork: () -> Unit,
) {
    val time = remember(refreshedAt) {
        java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(refreshedAt))
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Text("其他 Codex 实例正在使用此会话", style = MaterialTheme.typography.titleSmall)
        Text(
            "只读历史 · $time 更新。重试会刷新记录，原实例释放后可继续对话。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(onClick = onFork, enabled = !retrying, modifier = Modifier.weight(1f)) {
                Text("分叉会话")
            }
            Button(onClick = onRetry, enabled = !retrying, modifier = Modifier.weight(1f)) {
                Text(if (retrying) "正在加入…" else "重试加入")
            }
        }
    }
}

@Composable
private fun HistoryPagingControl(
    isLoading: Boolean,
    error: UserFacingError?,
    onLoad: () -> Unit,
    onRetry: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            isLoading -> {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    "正在加载更早内容",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            error != null -> TextButton(onClick = onRetry) {
                Text("${error.summary}，点击重试")
            }

            else -> TextButton(onClick = onLoad) {
                Text("加载更早内容")
            }
        }
    }
}

internal fun chatBottomContentPadding(
    bottomControlsHeight: Dp,
    bottomSystemPadding: Dp,
): Dp = maxOf(bottomControlsHeight, ChatComposerOverlayMinHeight) + bottomSystemPadding

@Composable
private fun ConversationAccessoryPanels(
    conversation: ConversationState,
    state: ChatUiState,
    onRetrySubAgents: () -> Unit,
    onRetryQueue: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onTerminateCommand: (String) -> Unit,
    onWithdrawQueue: (String, Boolean) -> Unit,
    onLocateQuestion: () -> Unit,
) {
    val density = LocalDensity.current
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val bottomInset = maxOf(WindowInsets.ime.getBottom(density), WindowInsets.navigationBars.getBottom(density))
    val availableHeight = with(density) { (windowHeight - bottomInset).coerceAtLeast(0).toDp() }
    val connected = state.connectionStatus is ConnectionStatus.Connected
    key(conversation.serverId, conversation.threadId) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .heightIn(max = minOf(320.dp, availableHeight * 0.4f))
                .verticalScroll(rememberScrollState()),
        ) {
            if (conversation.history.recentAsyncQuestion() != null) {
                TextButton(onClick = onLocateQuestion) { Text("查看最近提问") }
            }
            ThreadQueuePanel(
                threadId = conversation.threadId,
                queue = conversation.runtimeStatus.queue,
                connected = connected,
                enabled = !conversation.isViewOnly && !state.isSendingDraft && !state.isPreparingAttachment,
                canRestoreToComposer = !state.draft.hasContent,
                operationId = state.queueOperationId,
                onWithdraw = onWithdrawQueue,
                onRetry = onRetryQueue,
            )
            RuntimeStatusPanel(
                conversation = conversation,
                connected = connected,
                runtimeStatus = conversation.runtimeStatus,
            )
            if (conversation.isRunning) {
                conversation.plan?.takeIf { it.steps.isNotEmpty() }?.let { plan ->
                    key(conversation.activeTurnId) { ActivePlanCard(plan) }
                }
            }
            SubAgentsPanel(
                agents = state.subAgents.agents,
                stale = state.subAgents.isStale,
                error = state.subAgents.error,
                connected = connected,
                onRetry = onRetrySubAgents,
                onOpenConversation = onOpenConversation,
            )
            BackgroundCommandsPanel(
                commands = conversation.backgroundTerminals,
                error = conversation.backgroundTerminalsError,
                terminatingProcessIds = state.terminatingBackgroundProcessIds,
                onTerminate = onTerminateCommand,
                canTerminate = connected && !conversation.isViewOnly,
            )
        }
    }
}

private sealed interface ChatDialog {
    data object Rename : ChatDialog
    data object Fork : ChatDialog
    data object Review : ChatDialog
    data object Goal : ChatDialog
}
