package com.tapmyagent.android.ui.screens.chat

import androidx.lifecycle.ViewModel
import com.tapmyagent.android.data.remote.checkInputSize
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.tapmyagent.android.domain.ApprovalChoice
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ConversationDraft
import com.tapmyagent.android.domain.DraftAttachment
import com.tapmyagent.android.domain.DesktopMessage
import com.tapmyagent.android.domain.DraftKey
import com.tapmyagent.android.domain.DraftRepository
import com.tapmyagent.android.domain.DraftTarget
import com.tapmyagent.android.domain.PermissionSelection
import com.tapmyagent.android.domain.withMode
import kotlinx.coroutines.flow.first
import com.tapmyagent.android.domain.QueueWithdrawalCoordinator
import com.tapmyagent.android.domain.QueueWithdrawalState
import com.tapmyagent.android.domain.ReviewDelivery
import com.tapmyagent.android.domain.ReviewTarget
import com.tapmyagent.android.domain.RemoteFileMetadata
import com.tapmyagent.android.domain.ThreadGoalStatus
import com.tapmyagent.android.domain.TurnOptions
import com.tapmyagent.android.domain.TurnDetailsState
import com.tapmyagent.android.domain.UserInputPart
import com.tapmyagent.android.domain.quickPhraseInput
import com.tapmyagent.android.domain.InputResourceLoadResult
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import com.tapmyagent.android.data.local.ReadingTranscript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.io.OutputStream
import java.util.UUID

class ChatViewModel(
    private val repository: AgentRepository,
    private val draftRepository: DraftRepository,
    private val queueWithdrawalCoordinator: QueueWithdrawalCoordinator,
    private val serverId: String,
    private val threadId: String,
) : ViewModel() {
    internal val tasks get() = repository.tasks
    internal val attention get() = repository.threadAttention
    internal fun viewed() = repository.markThreadViewed(serverId, threadId)
    internal val draftKey = DraftKey(serverId, DraftTarget.Thread(threadId))
    internal val outbox by lazy { repository.desktopOutbox(serverId, threadId) }
    private val withdrawalState = queueWithdrawalCoordinator.state(draftKey)
    private val mutableState = MutableStateFlow(withdrawalState.value.let { withdrawal ->
        ChatUiState(
            isSendingDraft = withdrawal.operationId != null,
            queueOperationId = withdrawal.operationId,
        )
    })
    private val mutableEvents = Channel<ChatEvent>(Channel.BUFFERED)
    val state: StateFlow<ChatUiState> = mutableState
    val events = mutableEvents.receiveAsFlow()
    private var draftInitialized = false
    private var explicitOptions = false
    private var visible = false
    private var conversationJob: Job? = null
    private var conversationReady: CompletableDeferred<Unit>? = null
    private var subAgentsJob: Job? = null
    private var modelListJob: Job? = null
    private var historyPagingJob: Job? = null
    private val turnDetailsJobs = mutableMapOf<String, Job>()
    private var appliedRestoredDraftRevision: String? = null

    private val queueBusy: Boolean
        get() = withdrawalState.value.operationId != null || mutableState.value.queueOperationId != null

    init {
        viewModelScope.launch {
            withdrawalState.collectLatest(::applyWithdrawalState)
        }
        viewModelScope.launch {
            draftRepository.failures.collectLatest { failure ->
                if (failure.key == draftKey) {
                    mutableState.update {
                        it.copy(screenError = failure.error.toUserFacingError("保存草稿失败"))
                    }
                }
            }
        }
        viewModelScope.launch {
            runSuspendCatching { repository.getGoal(serverId, threadId) }
                .onSuccess { goal -> mutableState.update { it.copy(goal = goal) } }
        }
        viewModelScope.launch {
            repository.connectionStatuses.collectLatest { statuses ->
                val next = statuses[serverId] ?: ConnectionStatus.Disconnected
                val reopen = mutableState.value.shouldReopen(visible, next)
                mutableState.update { it.copy(connectionStatus = next) }
                if (reopen) resumeConversation()
            }
        }
    }

    fun resumeConversation(reconnect: Boolean = false) {
        visible = true
        tasks.rememberThread(serverId, threadId)
        if (conversationJob?.isActive == true) return
        if (mutableState.value.conversation == null) mutableState.update {
            it.copy(isLoading = true, screenError = null)
        }
        subAgentsJob?.cancel()
        val ready = CompletableDeferred<Unit>()
        conversationReady = ready
        loadModels()
        subAgentsJob = viewModelScope.launch {
            repository.observeSubAgents(serverId, threadId).collectLatest { value ->
                mutableState.update { it.copy(subAgents = value) }
            }
        }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val restoredResult = if (draftInitialized) {
                Result.success<ConversationDraft?>(null)
            } else {
                runSuspendCatching { queueWithdrawalCoordinator.loadDraft(draftKey) }
            }
            var conversationOpened = false
            try {
                val prefs = repository.permissionStore.observe(serverId, threadId).first()
                mutableState.update { it.copy(permissions = prefs) }
                if (capabilities?.receipts == true) mutableState.update { it.copy(receiptPending = repository.receiptPending(serverId, threadId)) }
                if (state.value.conversation == null && restoredResult.isSuccess) {
                    val cached = withContext(Dispatchers.IO) {
                        repository.cache.read(serverId, "chat:$threadId")?.let {
                            runCatching { Json.decodeFromString<ReadingTranscript>(it) }.getOrNull()
                        }
                    }
                    if (cached != null && cached.turns.isNotEmpty()) {
                        val snapshot = cached.restore(serverId, repository.servers.value.find { it.id == serverId }?.name.orEmpty(), threadId)
                        val saved = restoredResult.getOrNull() as? ConversationDraft.Thread
                        if (!draftInitialized) {
                            explicitOptions = saved != null && !saved.useConversationDefaults
                            draftInitialized = true
                        }
                        mutableState.update { it.copy(conversation = snapshot, isLoading = false, fromCache = true,
                            draft = saved?.toChatDraft(snapshot, prefs.remembered) ?: it.draft) }
                    }
                }
                if (reconnect) repository.connect(serverId)
                val conversation = repository.openConversation(serverId, threadId)
                if (capabilities?.receipts == true) mutableState.update { it.copy(receiptPending = repository.receiptPending(serverId, threadId)) }
                conversationOpened = true
                if (capabilities?.receipts == true) {
                    if (state.value.receiptPending) recoverReceipt()
                    else runSuspendCatching { outbox.restore() }.onFailure(::showError)
                }
                ready.complete(Unit)
                conversation.collectLatest { value ->
                    val initialDraft = if (draftInitialized) {
                        null
                    } else {
                        draftInitialized = true
                        val saved = restoredResult.getOrNull() as? ConversationDraft.Thread
                        explicitOptions = saved != null && !saved.useConversationDefaults
                        saved?.toChatDraft(value, prefs.remembered) ?: ChatDraft(options = value.defaultTurnOptions(prefs.remembered))
                    }
                    mutableState.update {
                        it.copy(
                            conversation = value, fromCache = false,
                            goal = if (value.goalLoaded) value.goal else it.goal,
                            draft = initialDraft ?: it.refreshedDraft(value, explicitOptions),
                            isLoading = false,
                            screenError = restoredResult.exceptionOrNull()
                                ?.toUserFacingError("无法恢复草稿")
                                ?: it.screenError,
                        )
                    }
                    if (!value.needsSync && value.history.turns.isNotEmpty()) {
                        delay(450)
                        withContext(Dispatchers.IO) {
                            repository.cache.write(serverId, "chat:$threadId", Json.encodeToString(ReadingTranscript.capture(value)))
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                mutableState.update {
                    it.copy(
                        isLoading = false,
                        screenError = error.toUserFacingError("无法打开会话"),
                    )
                }
            } finally {
                ready.cancel()
                if (conversationReady === ready) {
                    conversationReady = null
                    conversationJob = null
                    subAgentsJob?.cancel()
                }
                if (conversationOpened) repository.releaseConversation(serverId, threadId)
            }
        }
        conversationJob = job
        job.start()
    }

    fun pauseConversation() {
        visible = false
        conversationReady?.cancel()
        conversationReady = null
        conversationJob?.cancel()
        conversationJob = null
        subAgentsJob?.cancel()
        subAgentsJob = null
        historyPagingJob?.cancel()
        turnDetailsJobs.values.toList().forEach { it.cancel() }
        turnDetailsJobs.clear()
    }

    fun retryWriter() {
        val state = mutableState.value
        val current = state.conversation ?: return
        if (state.retryingWriter || (current.lockedSnapshotAt == null && !current.needsSync)) return
        mutableState.update { it.copy(retryingWriter = true, screenError = null) }
        viewModelScope.launch {
            try {
                runSuspendCatching {
                    repository.connect(serverId)
                    repository.retryWriter(serverId, threadId)
                }.onFailure { showError(it) }
            } finally {
                mutableState.update { it.copy(retryingWriter = false) }
            }
        }
    }

    fun refreshSubAgents() = repository.refreshSubAgents(serverId, threadId)

    fun refreshRuntimeQueue() = repository.refreshRuntimeQueue(serverId, threadId)

    fun loadOlderTurns() = requestOlderTurns(retry = false)

    fun retryOlderTurns() = requestOlderTurns(retry = true)

    fun loadTurnDetails(turnId: String) = requestTurnDetails(turnId, retry = false)

    fun retryTurnDetails(turnId: String) = requestTurnDetails(turnId, retry = true)

    private fun requestTurnDetails(turnId: String, retry: Boolean) {
        val ready = conversationReady ?: return
        if (turnId in turnDetailsJobs) return
        val turn = mutableState.value.conversation?.history?.turns?.firstOrNull { it.id == turnId } ?: return
        if (
            turn.detailsState == TurnDetailsState.Loaded ||
            turn.detailsState is TurnDetailsState.Loading ||
            (!retry && turn.detailsState is TurnDetailsState.Failed)
        ) {
            return
        }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                ready.await()
                repository.loadConversationTurnDetails(serverId, threadId, turnId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                showError(error)
            } finally {
                if (turnDetailsJobs[turnId] === coroutineContext[Job]) turnDetailsJobs.remove(turnId)
            }
        }
        turnDetailsJobs[turnId] = job
        job.start()
    }

    private fun requestOlderTurns(retry: Boolean) {
        if (historyPagingJob != null) return
        val history = mutableState.value.conversation?.history ?: return
        if (
            history.olderTurnsCursor == null ||
            history.isLoadingOlderTurns ||
            (!retry && history.olderTurnsError != null)
        ) {
            return
        }
        historyPagingJob = viewModelScope.launch {
            try {
                repository.loadOlderConversationTurns(serverId, threadId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                showError(error)
            } finally {
                historyPagingJob = null
            }
        }
    }

    private val capabilities get() = repository.servers.value.find { it.id == serverId }?.engine?.capabilities

    fun updateDraftMessage(message: String) {
        if (queueBusy) return
        if (capabilities?.receipts == true) {
            val state = mutableState.value
            if (state.isSendingDraft || state.receiptPending) return
            if (message.isBlank() || state.draft.message.isBlank()) {
                updateDraft { it.copy(message = message, inputRevision = state.conversation?.inputRevision) }
                return
            }
        }
        updateDraft { it.copy(message = message) }
    }

    suspend fun selectPermission(choice: PermissionSelection) {
        val state = mutableState.value
        check(!queueBusy && !state.isSendingDraft && state.conversation?.isViewOnly == false &&
            !state.conversation.isRunning && state.conversation.activeTurnId == null && !state.conversation.needsSync)
        val prefs = repository.permissionStore.save(serverId, threadId, choice)
        mutableState.update { it.copy(permissions = prefs) }
        updateDraftOptions(mutableState.value.draft.options.withMode(choice.mode))
    }

    fun updateDraftOptions(options: TurnOptions) {
        if (queueBusy) return
        explicitOptions = true
        updateDraft { it.copy(options = options) }
    }

    fun addDraftAttachment(input: UserInputPart, previewUri: String? = null) {
        runCatching { (mutableState.value.draft.attachments.map(DraftAttachment::input) + input).checkInputSize() }
            .onFailure { reportInputError(it); return }
        if (queueBusy) return
        mutableState.update {
            it.copy(
                draft = it.draft.copy(
                    attachments = it.draft.attachments + DraftAttachment(
                        id = UUID.randomUUID().toString(),
                        input = input,
                        previewUri = previewUri,
                    ),
                ),
            )
        }
        scheduleDraft()
    }

    fun removeDraftAttachment(id: String) {
        if (queueBusy) return
        mutableState.update {
            it.copy(draft = it.draft.copy(attachments = it.draft.attachments.filterNot { item -> item.id == id }))
        }
        scheduleDraft()
    }

    private var recovery: Job? = null
    private fun recoverReceipt() {
        if (recovery?.isActive == true) return
        recovery = viewModelScope.launch {
            while (state.value.receiptPending) {
                delay(1500)
                val current = state.value
                if (current.fromCache || current.connectionStatus !is ConnectionStatus.Connected) continue
                val draft = current.draft
                val result = runSuspendCatching {
                    repository.submitWithReceipt(serverId, threadId, null, draft.message, true) {
                        if (state.value.draft == draft) {
                            draftRepository.delete(draftKey)
                            mutableState.update { it.copy(draft = ChatDraft()) }
                        }
                    }
                }
                if (!repository.receiptPending(serverId, threadId)) {
                    mutableState.update { it.copy(receiptPending = false) }
                    result.exceptionOrNull()?.let(::showError)
                    outbox.restore()
                } else delay(2500)
            }
        }
    }

    internal suspend fun details(section: String, query: String) = repository.desktopInspect(serverId, threadId, section, query)

    internal fun controlDesktop(key: String, stop: Boolean) {
        val current = state.value
        val conversation = current.conversation ?: return
        if (current.isSendingDraft || current.receiptPending || current.fromCache || conversation.needsSync ||
            !conversation.isRunning || !conversation.desktopQueue || conversation.desktopLive?.key != key ||
            capabilities?.desktopControl != true || current.connectionStatus !is ConnectionStatus.Connected) return
        val draft = current.draft
        val text = if (stop) null else draft.message.trim()
        if (text != null && (text.isBlank() || text.toByteArray().size > 8192 || '\u0000' in text || draft.attachments.isNotEmpty())) {
            showError(IllegalArgumentException("本轮补充仅支持 8192 字节以内的纯文本"))
            return
        }
        mutableState.update { it.copy(isSendingDraft = true) }
        viewModelScope.launch {
            val feedback = runSuspendCatching {
                when (repository.desktopControl(serverId, threadId, key, text)) {
                    "offered" -> {
                        if (!stop && state.value.draft == draft) {
                            updateDraft { it.copy(message = "", inputRevision = null) }
                            flushDraft()
                        }
                        if (stop) "已向 AGY 请求停止，以桌面状态为准" else "补充已交给 AGY Hook，请查看会话结果"
                    }
                    "expired" -> "未执行，本轮已变化或等待超时"
                    else -> "结果待确认，请查看桌面记录"
                }
            }.getOrElse { "未能确认操作，请核对桌面记录。不会自动重试" }
            mutableState.update { it.copy(isSendingDraft = false, queueFeedback = feedback) }
        }
    }

    internal fun sendDesktop(phrase: String? = null) {
        val current = state.value
        val conversation = current.conversation ?: return
        if (!conversation.desktopQueue || current.isSendingDraft || current.receiptPending ||
            current.connectionStatus !is ConnectionStatus.Connected || current.fromCache || capabilities?.submit != true) return
        val draft = current.draft
        val queued = conversation.isRunning || outbox.messages.value.isNotEmpty()
        if (!queued && phrase == null && draft.inputRevision != null && draft.inputRevision != conversation.inputRevision) {
            updateDraft { it.copy(inputRevision = conversation.inputRevision) }
            showError(IllegalArgumentException("会话已更新，请查看最新回复后再发送"))
            return
        }
        val revision = if (queued) null else conversation.inputRevision ?: return
        val item = DesktopMessage((phrase ?: draft.message).trim(), draft.options.model, revision)
        mutableState.update { it.copy(isSendingDraft = true) }
        viewModelScope.launch {
            runSuspendCatching {
                val result = runSuspendCatching { outbox.enqueue(item) }
                val latest = state.value.draft
                val next = latest.afterDesktopEnqueue(draft, phrase != null, result.isSuccess)
                result.getOrThrow()
                if (next !== latest) {
                    updateDraft { if (it === latest) next else it }
                    flushDraft()
                }
            }.onFailure(::showError)
            mutableState.update { it.copy(isSendingDraft = false) }
        }
    }

    internal fun withdrawDesktop(item: DesktopMessage, restore: Boolean) {
        viewModelScope.launch {
            runSuspendCatching {
                val removed = outbox.withdraw(item.id)
                if (restore) updateDraft { old ->
                    old.copy(message = listOf(old.message, removed.text).filter { it.isNotBlank() }.joinToString("\n"),
                        inputRevision = state.value.conversation?.inputRevision)
                }
            }.onFailure(::showError)
        }
    }

    fun sendDraft() {
        if (queueBusy) return
        val current = mutableState.value
        if (current.conversation?.isViewOnly == true) return
        if (current.isSendingDraft || current.connectionStatus !is ConnectionStatus.Connected) return
        val draft = current.draft
        if (capabilities?.shell == true && isShellCommandInput(draft.message)) {
            sendShellDraft(current, draft)
            return
        }
        val input = draft.toInput()
        if (input.isEmpty()) return
        submitDraft(draft) { delivered ->
            repository.sendMessage(serverId, threadId, input, draft.options, delivered)
        }
    }

    private fun sendShellDraft(current: ChatUiState, draft: ChatDraft) {
        val blockReason = shellCommandBlockReason(
            message = draft.message,
            attachmentCount = draft.attachments.size,
            isRunning = current.conversation?.isRunning == true,
        )
        val command = shellCommandFromInput(draft.message)
        val validationError = blockReason ?: if (command == null) "Shell 命令不能为空" else null
        if (validationError != null) {
            reportInputError(IllegalArgumentException(validationError))
            return
        }
        submitDraft(draft) { delivered ->
            repository.runShellCommand(serverId, threadId, requireNotNull(command))
            delivered()
            false
        }
    }

    fun setPreparingAttachment(preparing: Boolean) {
        mutableState.update { it.copy(isPreparingAttachment = preparing) }
    }

    fun queueDraft() {
        if (queueBusy) return
        val current = mutableState.value
        if (current.conversation?.isViewOnly != false || current.isSendingDraft || current.isPreparingAttachment ||
            current.connectionStatus !is ConnectionStatus.Connected) return
        val draft = current.draft
        if (capabilities?.shell == true && isShellCommandInput(draft.message)) return
        val input = draft.toInput()
        if (input.isEmpty()) return
        submitDraft(draft, failureFeedback = "排队结果未确认，请刷新队列后再重试") { delivered ->
            repository.queueInput(serverId, threadId, input, delivered)
            false
        }
    }

    fun clearQueueFeedback() {
        queueWithdrawalCoordinator.clearFeedback(draftKey)
        mutableState.update { it.copy(queueFeedback = null) }
    }

    fun withdrawQueuedInput(entryId: String, restoreToComposer: Boolean) {
        if (queueBusy) return
        val current = mutableState.value
        val conversation = current.conversation ?: return
        val queue = conversation.runtimeStatus.queue ?: return
        if (conversation.isViewOnly || current.isSendingDraft || current.isPreparingAttachment ||
            current.connectionStatus !is ConnectionStatus.Connected || queue.loading || queue.stale || queue.error != null) return
        if (restoreToComposer && current.draft.hasContent) {
            mutableState.update { it.copy(queueFeedback = "请先发送或清空输入框，再移回排队消息") }
            return
        }
        val entry = queue.entries.firstOrNull { it.id == entryId } ?: return
        val restored = if (restoreToComposer) current.draft.restoreQueuedInput(entry.input).toStoredDraft(conversation, explicitOptions) else null
        if (queueWithdrawalCoordinator.withdraw(draftKey, entry.id, restored)) {
            applyWithdrawalState(withdrawalState.value)
        }
    }

    private fun applyWithdrawalState(withdrawal: QueueWithdrawalState) {
        if (withdrawalState.value !== withdrawal) return
        val restored = withdrawal.restoredDraft?.takeIf { it.revision != appliedRestoredDraftRevision }
        if (restored != null) {
            explicitOptions = !restored.useConversationDefaults
            appliedRestoredDraftRevision = restored.revision
            draftInitialized = true
        }
        mutableState.update { current ->
            current.copy(
                isSendingDraft = withdrawal.operationId != null ||
                    (current.isSendingDraft && current.queueOperationId == null),
                queueOperationId = withdrawal.operationId,
                draft = restored?.toChatDraft(current.conversation, current.permissions.remembered) ?: current.draft,
                queueFeedback = withdrawal.feedback,
                screenError = withdrawal.error ?: current.screenError,
            )
        }
    }

    fun sendQuickPhrase(content: String) {
        if (queueBusy) return
        val current = mutableState.value
        if (current.conversation?.isViewOnly == true) return
        if (current.isSendingDraft || current.connectionStatus !is ConnectionStatus.Connected) return
        val input = quickPhraseInput(content)
        mutableState.update { it.copy(isSendingDraft = true, screenError = null) }
        viewModelScope.launch {
            runSuspendCatching {
                repository.sendMessage(serverId, threadId, input, current.draft.options)
            }.onSuccess { finishAuxiliarySend(current.draft, it) }.onFailure(::showError)
            mutableState.update { it.copy(isSendingDraft = false) }
        }
    }

    suspend fun replyToAsyncQuestion(text: String): Boolean {
        if (queueBusy) return false
        val current = mutableState.value
        if (text.isBlank() || current.conversation == null || current.conversation.isViewOnly) return false
        if (current.isSendingDraft || current.connectionStatus !is ConnectionStatus.Connected) return false
        mutableState.update { it.copy(isSendingDraft = true, screenError = null) }
        return viewModelScope.async {
            try {
                runSuspendCatching {
                    repository.sendMessage(
                        serverId,
                        threadId,
                        listOf(UserInputPart.Text(text)),
                        current.draft.options,
                    )
                }.onSuccess { finishAuxiliarySend(current.draft, it) }.onFailure(::showError).isSuccess
            } finally {
                mutableState.update { it.copy(isSendingDraft = false) }
            }
        }.await()
    }

    fun reportInputError(error: Throwable) {
        mutableState.update { it.copy(screenError = error.toUserFacingError("无法添加输入")) }
    }

    fun interrupt() {
        viewModelScope.launch {
            runSuspendCatching { repository.interrupt(serverId, threadId) }
                .onFailure(::showError)
        }
    }

    fun terminateBackgroundCommand(processId: String) {
        val current = mutableState.value
        if (processId in current.terminatingBackgroundProcessIds) return
        mutableState.update {
            it.copy(
                terminatingBackgroundProcessIds = it.terminatingBackgroundProcessIds + processId,
                screenError = null,
            )
        }
        viewModelScope.launch {
            runSuspendCatching {
                repository.terminateBackgroundTerminal(serverId, threadId, processId)
            }.onFailure(::showError)
            mutableState.update {
                it.copy(
                    terminatingBackgroundProcessIds =
                        it.terminatingBackgroundProcessIds - processId,
                )
            }
        }
    }

    suspend fun runShellCommand(command: String): Boolean {
        if (queueBusy) return false
        val current = mutableState.value
        if (current.conversation?.isViewOnly == true) {
            showError(IllegalStateException("此会话当前仅可查看"))
            return false
        }
        if (current.connectionStatus !is ConnectionStatus.Connected) {
            showError(IllegalStateException("服务器已断开"))
            return false
        }
        if (current.conversation?.isRunning == true) {
            showError(IllegalStateException("当前任务结束后才能执行 Shell 命令"))
            return false
        }
        return runSuspendCatching {
            repository.runShellCommand(serverId, threadId, command)
        }.onFailure(::showError).isSuccess
    }

    suspend fun getRemoteFileMetadata(path: String): RemoteFileMetadata =
        repository.fileApi(serverId, threadId).getFileMetadata(path)

    suspend fun readRemoteFilePreview(path: String): ByteArray =
        repository.fileApi(serverId, threadId).readFilePreview(path)

    suspend fun downloadRemoteFile(path: String, output: OutputStream): Long =
        repository.fileApi(serverId, threadId).downloadFile(path, output)

    fun compact() {
        if (mutableState.value.conversation?.isViewOnly == true) return
        viewModelScope.launch {
            runSuspendCatching { repository.compactConversation(serverId, threadId) }
                .onFailure(::showError)
        }
    }

    fun rename(name: String) {
        viewModelScope.launch {
            runSuspendCatching {
                repository.renameConversation(serverId, threadId, name)
                draftRepository.renameThread(serverId, threadId, name.trim())
            }
                .onFailure(::showError)
        }
    }

    fun fork(lastTurnId: String? = null) {
        val current = mutableState.value
        if (current.forkRequest != null) return
        val conversation = current.conversation ?: return
        val turn = lastTurnId?.let { requestedTurnId ->
            requireNotNull(
                buildForkTurns(conversation.history.turns, conversation.activeTurnId)
                    .firstOrNull { it.turnId == requestedTurnId },
            ) { "无法分叉未完成或不存在的回合：$requestedTurnId" }
        }
        val announcement = forkAnnouncement(conversation.title, turn)
        mutableState.update { it.copy(forkRequest = ForkRequest(lastTurnId)) }
        viewModelScope.launch {
            runSuspendCatching { repository.forkConversation(serverId, threadId, lastTurnId) }
                .onSuccess { forkedThreadId ->
                    mutableState.update { it.copy(forkRequest = null) }
                    mutableEvents.send(ChatEvent.OpenConversation(forkedThreadId, announcement))
                }
                .onFailure { error ->
                    mutableState.update { it.copy(forkRequest = null) }
                    showError(error)
                }
        }
    }

    fun review(target: ReviewTarget, delivery: ReviewDelivery) {
        if (mutableState.value.conversation?.isViewOnly == true) return
        viewModelScope.launch {
            runSuspendCatching { repository.reviewConversation(serverId, threadId, target, delivery) }
                .onSuccess { reviewThreadId ->
                    if (reviewThreadId != threadId) mutableEvents.send(ChatEvent.OpenConversation(reviewThreadId))
                }
                .onFailure(::showError)
        }
    }

    fun setGoal(objective: String, status: ThreadGoalStatus, tokenBudget: Long?) {
        if (mutableState.value.conversation?.isViewOnly == true) return
        viewModelScope.launch {
            runSuspendCatching { repository.setGoal(serverId, threadId, objective, status, tokenBudget) }
                .onSuccess { goal -> mutableState.update { it.copy(goal = goal) } }
                .onFailure(::showError)
        }
    }

    fun clearGoal() {
        if (mutableState.value.conversation?.isViewOnly == true) return
        viewModelScope.launch {
            runSuspendCatching { repository.clearGoal(serverId, threadId) }
                .onSuccess { mutableState.update { it.copy(goal = null) } }
                .onFailure(::showError)
        }
    }

    internal suspend fun desktopSuggestions(trigger: Char, query: String) =
        repository.desktopSuggestions(serverId, threadId, trigger, query)

    internal suspend fun searchProject(query: String): List<String> {
        val conversation = state.value.conversation ?: return emptyList()
        return repository.searchProject(serverId, conversation.cwd, query)
    }

    internal suspend fun loadInputResources(trigger: Char): InputResourceLoadResult {
        val conversation = state.value.conversation ?: return InputResourceLoadResult()
        if (capabilities?.runtimeTools != true || state.value.fromCache) return InputResourceLoadResult()
        return repository.inputResources(serverId, trigger, conversation.cwd, threadId)
    }

    fun loadModels(forceRefresh: Boolean = false) {
        if (modelListJob?.isActive == true) return
        val current = mutableState.value.modelListState
        if (!forceRefresh && current is ModelListState.Ready) return
        modelListJob = viewModelScope.launch {
            val previous = (current as? ModelListState.Ready)?.models
            if (previous == null) {
                mutableState.update { it.copy(modelListState = ModelListState.Loading) }
            }
            runSuspendCatching { repository.models(serverId) }
                .onSuccess { models ->
                    mutableState.update { it.copy(modelListState = ModelListState.Ready(models)) }
                }
                .onFailure { error ->
                    mutableState.update {
                        it.copy(
                            modelListState = previous
                                ?.let(ModelListState::Ready)
                                ?: ModelListState.Failed(error.toUserFacingError("无法加载模型")),
                        )
                    }
                }
        }
    }

    fun respondToApproval(requestKey: String, decision: ApprovalChoice) {
        runCatching {
            repository.respondToApproval(serverId, threadId, requestKey, decision)
        }.onFailure(::showError)
    }

    fun respondToQuestions(requestKey: String, answers: Map<String, List<String>>) {
        runCatching {
            repository.respondToQuestions(serverId, threadId, requestKey, answers)
        }.onFailure(::showError)
    }

    fun respondToMcpElicitation(requestKey: String, action: String, contentJson: String?) {
        runCatching {
            val content = contentJson?.takeIf(String::isNotBlank)?.let { Json.parseToJsonElement(it) }
            repository.respondToMcpElicitation(serverId, threadId, requestKey, action, content)
        }.onFailure(::showError)
    }

    fun respondToPermissions(
        requestKey: String,
        requestedPermissions: String,
        grant: Boolean,
        session: Boolean,
        strictAutoReview: Boolean,
    ) {
        runCatching {
            val permissions = if (grant) {
                Json.parseToJsonElement(requestedPermissions) as JsonObject
            } else {
                buildJsonObject {}
            }
            repository.respondToPermissions(
                serverId,
                threadId,
                requestKey,
                permissions,
                session,
                strictAutoReview,
            )
        }.onFailure(::showError)
    }

    fun clearError() {
        queueWithdrawalCoordinator.clearError(draftKey)
        repository.clearConversationError(serverId, threadId)
        mutableState.update { it.copy(screenError = null) }
    }

    fun flushDraft() {
        draftRepository.flush(draftKey)
    }

    override fun onCleared() {
        pauseConversation()
        flushDraft()
    }

    private fun showError(error: Throwable) {
        mutableState.update { it.copy(screenError = error.toUserFacingError()) }
    }

    private fun finishAuxiliarySend(draft: ChatDraft, newTurn: Boolean) {
        if (!newTurn || mutableState.value.draft != draft) return
        explicitOptions = false
        mutableState.update { it.copy(draft = it.afterSend(newTurn = true, clearMessage = false)) }
        if (draft.message.isNotBlank() || draft.attachments.isNotEmpty()) scheduleDraft()
    }

    private fun submitDraft(
        draft: ChatDraft,
        failureFeedback: String? = null,
        send: suspend (onDelivered: suspend () -> Unit) -> Boolean,
    ) {
        val conversation = mutableState.value.conversation ?: return
        val snapshot = draft.toStoredDraft(conversation, explicitOptions)
        mutableState.update { it.copy(isSendingDraft = true, screenError = null) }
        viewModelScope.launch {
            runSuspendCatching {
                sendStoredDraft(snapshot, draftRepository, send)
            }.onSuccess { newTurn ->
                queueWithdrawalCoordinator.draftChanged(draftKey)
                if (newTurn && mutableState.value.draft == draft) explicitOptions = false
                mutableState.update { state ->
                    state.copy(
                        draft = if (state.draft == draft) {
                            state.afterSend(newTurn, clearMessage = true)
                        } else {
                            state.draft
                        },
                        isSendingDraft = false,
                    )
                }
            }.onFailure { error ->
                mutableState.update {
                    it.copy(isSendingDraft = false, queueFeedback = failureFeedback ?: it.queueFeedback)
                }
                showError(error)
            }
        }
    }

    private fun updateDraft(transform: (ChatDraft) -> ChatDraft) {
        mutableState.update { it.copy(draft = transform(it.draft)) }
        scheduleDraft()
    }

    private fun scheduleDraft() {
        val state = mutableState.value
        val conversation = state.conversation ?: return
        draftRepository.schedule(state.draft.toStoredDraft(conversation, explicitOptions))
        queueWithdrawalCoordinator.draftChanged(draftKey)
    }

    companion object {
        fun factory(
            repository: AgentRepository,
            draftRepository: DraftRepository,
            queueWithdrawalCoordinator: QueueWithdrawalCoordinator,
            serverId: String,
            threadId: String,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { ChatViewModel(repository, draftRepository, queueWithdrawalCoordinator, serverId, threadId) }
        }
    }
}
