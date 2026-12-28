package com.tapmyagent.android.ui.screens.home

import androidx.lifecycle.ViewModel
import com.tapmyagent.android.data.remote.checkInputSize
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.ConversationDraft
import com.tapmyagent.android.domain.DraftAttachment
import com.tapmyagent.android.domain.DraftKey
import com.tapmyagent.android.domain.DraftTarget
import com.tapmyagent.android.domain.matchesProject
import com.tapmyagent.android.domain.projectDraftKey
import com.tapmyagent.android.domain.PermissionMode
import com.tapmyagent.android.domain.permissionLabel
import com.tapmyagent.android.domain.DraftRepository
import com.tapmyagent.android.domain.FeatureEntry
import com.tapmyagent.android.domain.PermissionPreferences
import com.tapmyagent.android.domain.PermissionSelection
import com.tapmyagent.android.domain.withMode
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.ThreadOptions
import com.tapmyagent.android.domain.TurnOptions
import com.tapmyagent.android.domain.UserInputPart
import com.tapmyagent.android.domain.UserFacingError
import com.tapmyagent.android.domain.newDraftRevision
import com.tapmyagent.android.domain.quickPhraseInput
import com.tapmyagent.android.domain.loadInputResources
import com.tapmyagent.android.ui.screens.chat.isShellCommandInput
import com.tapmyagent.android.ui.screens.chat.shellCommandBlockReason
import com.tapmyagent.android.ui.screens.chat.shellCommandFromInput
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class NewTaskUiState(
    val serverId: String? = null,
    val message: String = "",
    val restoring: Boolean = true,
    val limitedRuntime: Boolean = false,
    val draftNotice: String? = null,
    // Keep old keys resolvable until their draft has been sent or explicitly reassigned.
    val originalDraftCwd: String? = null,
    val cwd: String = "",
    val projectId: String? = null,
    val options: ThreadOptions = ThreadOptions(),
    val permissions: PermissionPreferences = PermissionPreferences(),
    val attachments: List<DraftAttachment> = emptyList(),
    val inputResources: List<FeatureEntry> = emptyList(),
    val isLoadingResources: Boolean = false,
    val isCreatingConversation: Boolean = false,
    val errorMessage: UserFacingError? = null,
)

internal fun NewTaskUiState.storedProjectDraft(key: DraftKey) = ConversationDraft.NewTask(
    key.serverId, key.target.id, message, originalDraftCwd ?: cwd, options, attachments, System.currentTimeMillis(), newDraftRevision(),
)

internal fun NewTaskUiState.restoreProjectDraft(
    saved: ConversationDraft.NewTask,
    endpoint: String,
    recovery: Boolean = false,
): NewTaskUiState {
    require(saved.serverId == serverId)
    if (recovery) {
        require(cwd.isBlank() && projectId == null)
    } else {
        require(projectId != null || saved.cwd.trim() == cwd.trim())
        require(saved.key.matchesProject(endpoint, saved.cwd, projectId))
    }
    val dangerous = saved.options.permissionLabel().danger
    val notice = when {
        recovery -> "已找回草稿，请重新选择项目后发送。"
        saved.cwd != cwd -> "已恢复项目草稿，项目目录已变更，请核对后发送。"
        else -> "已恢复项目草稿。"
    }
    return copy(
        message = saved.message, attachments = saved.attachments,
        originalDraftCwd = saved.cwd.takeIf {
            recovery || saved.key != projectDraftKey(saved.serverId, endpoint, cwd, projectId)
        },
        options = if (dangerous) saved.options.withMode(PermissionMode.MANUAL) else saved.options,
        draftNotice = notice + if (dangerous) "已改为手动审批，请核对权限。" else "",
    )
}

internal suspend fun DraftRepository.loadProjectDraft(
    key: DraftKey, endpoint: String, projectId: String?, explicitId: String? = null,
): ConversationDraft.NewTask? {
    if (explicitId != null) {
        return requireNotNull(load(DraftKey(key.serverId, DraftTarget.NewTask(explicitId))) as? ConversationDraft.NewTask) {
            "草稿已更新或删除，请重新打开"
        }
    }
    val saved = load(key) as? ConversationDraft.NewTask
    if (saved != null || projectId == null) return saved
    val old = summaries.first().firstOrNull {
        it.key.serverId == key.serverId && it.key.target is DraftTarget.NewTask &&
            it.key.matchesProject(endpoint, it.cwd, projectId)
    } ?: return null
    return load(old.key) as? ConversationDraft.NewTask
}

sealed interface NewTaskEvent {
    data class OpenConversation(val serverId: String, val threadId: String) : NewTaskEvent
}

internal data class PendingFirstSend(
    val serverId: String,
    val cwd: String,
    val options: ThreadOptions,
    val quickPhrase: String?,
    val threadId: String,
    val projectId: String? = null,
) {
    fun matches(state: NewTaskUiState, phrase: String?): Boolean =
        serverId == state.serverId && cwd == state.cwd && projectId == state.projectId &&
            options == state.options && quickPhrase == phrase
}

class NewTaskViewModel(
    private val repository: AgentRepository,
    private val draftRepository: DraftRepository,
    private val routeServerId: String?,
    initialCwd: String?,
    initialProjectId: String? = null,
    initialDraftId: String? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(NewTaskUiState(cwd = initialCwd.orEmpty(), projectId = initialProjectId))
    private val mutableEvents = Channel<NewTaskEvent>(Channel.BUFFERED)
    private var pendingFirstSend: PendingFirstSend? = null
    private var pickedPermissions = false
    private var draftKey: DraftKey? = null
    private var endpoint = ""

    val state: StateFlow<NewTaskUiState> = mutableState
    val events = mutableEvents.receiveAsFlow()

    init {
        viewModelScope.launch {
            val serverId = routeServerId ?: repository.activeServerId.filterNotNull().first()
            runSuspendCatching {
                val server = repository.servers.first { list -> list.any { it.id == serverId } }
                    .first { it.id == serverId }
                endpoint = server.webSocketUrl
                mutableState.update { it.copy(limitedRuntime = !server.engine.capabilities.runtimeTools) }
                viewModelScope.launch {
                    draftRepository.failures.collect { if (it.key == draftKey) showError(it.error) }
                }
                repository.permissionStore.observe(serverId, null).collect { prefs ->
                    mutableState.update { state ->
                        state.copy(
                            serverId = serverId,
                            permissions = prefs,
                            options = if (pickedPermissions) state.options else state.options.withMode(prefs.newTasks),
                        )
                    }
                    if (draftKey == null) loadProject(mutableState.value.cwd, mutableState.value.projectId, initialDraftId)
                }
            }.onFailure(::showError)
        }
    }

    fun updateMessage(message: String) {
        updateEditor { it.copy(message = message) }
    }

    fun updateCwd(cwd: String, projectId: String? = null) {
        val old = state.value
        if (old.isCreatingConversation || old.restoring || (old.cwd == cwd && old.projectId == projectId && draftKey != null)) return
        flushDraft()
        pendingFirstSend = null
        mutableState.update { it.copy(restoring = true) }
        viewModelScope.launch { loadProject(cwd, projectId) }
    }

    private suspend fun loadProject(cwd: String, projectId: String?, explicitId: String? = null) {
        val old = state.value
        val key = projectDraftKey(requireNotNull(old.serverId), endpoint, cwd, projectId)
        val result = runSuspendCatching {
            val saved = draftRepository.loadProjectDraft(key, endpoint, projectId, explicitId)
            val fresh = NewTaskUiState(
                serverId = old.serverId, cwd = cwd, projectId = projectId, permissions = old.permissions, limitedRuntime = old.limitedRuntime,
                options = ThreadOptions(model = old.options.model, serviceTier = old.options.serviceTier)
                    .withMode(old.permissions.newTasks), restoring = false,
            )
            val unassigned = old.cwd.isBlank() && cwd.isNotBlank() &&
                (old.message.isNotBlank() || old.attachments.isNotEmpty())
            require(!unassigned || saved == null || saved.key == draftKey) {
                "该项目已有草稿，请先处理已有草稿或选择其他项目"
            }
            when {
                saved != null -> {
                    val recovery = explicitId != null && cwd.isBlank() && projectId == null && saved.key != key
                    val restored = fresh.restoreProjectDraft(saved, endpoint, recovery)
                    pickedPermissions = true
                    saved.key to restored
                }
                unassigned -> {
                    val moved = old.copy(cwd = cwd, projectId = projectId, originalDraftCwd = null,
                        inputResources = emptyList(), restoring = false)
                    val source = draftKey?.let { draftRepository.load(it) }
                    draftRepository.save(moved.storedProjectDraft(key))
                    if (source != null && source.key != key) draftRepository.deleteIfRevision(source.key, source.revision)
                    key to moved
                }
                else -> {
                    pickedPermissions = false
                    key to fresh
                }
            }
        }
        result.onSuccess { (loadedKey, next) ->
            draftKey = loadedKey
            mutableState.value = next
        }.onFailure { error ->
            mutableState.update { it.copy(restoring = false, errorMessage = error.toUserFacingError("恢复草稿失败")) }
        }
    }

    fun flushDraft() { draftKey?.let(draftRepository::flush) }

    override fun onCleared() {
        flushDraft()
        super.onCleared()
    }

    fun clearDraftNotice() { mutableState.update { it.copy(draftNotice = null) } }

    fun updateOptions(options: ThreadOptions) {
        if (mutableState.value.isCreatingConversation || mutableState.value.restoring) return
        val old = mutableState.value.options
        if (old.approvalPolicy != options.approvalPolicy || old.approvalsReviewer != options.approvalsReviewer ||
            old.sandboxMode != options.sandboxMode || old.configJson != options.configJson) pickedPermissions = true
        updateEditor { it.copy(options = options) }
    }

    suspend fun selectPermission(choice: PermissionSelection) {
        val server = requireNotNull(state.value.serverId)
        val key = draftKey
        check(!state.value.isCreatingConversation && !state.value.restoring)
        val prefs = repository.permissionStore.save(server, null, choice)
        check(key == draftKey && !state.value.restoring && !state.value.isCreatingConversation)
        pickedPermissions = !choice.changeDefault
        updateEditor { it.copy(permissions = prefs, options = it.options.withMode(choice.mode)) }
    }

    fun addAttachment(input: UserInputPart, previewUri: String? = null) {
        runCatching { (mutableState.value.attachments.map(DraftAttachment::input) + input).checkInputSize() }
            .onFailure { reportInputError(it); return }
        updateEditor { state ->
            state.copy(
                attachments = state.attachments + DraftAttachment(
                    id = UUID.randomUUID().toString(),
                    input = input,
                    previewUri = previewUri,
                ),
            )
        }
    }

    fun removeAttachment(id: String) {
        updateEditor { state ->
            state.copy(attachments = state.attachments.filterNot { it.id == id })
        }
    }

    fun reportInputError(error: Throwable) {
        mutableState.update { it.copy(errorMessage = error.toUserFacingError("无法添加输入")) }
    }

    suspend fun readRemoteFilePreview(path: String): ByteArray {
        val serverId = requireNotNull(mutableState.value.serverId) { "请先选择服务器" }
        return repository.readRemoteFilePreview(serverId, path)
    }

    fun loadInputResources(forceRefresh: Boolean = false) {
        if (state.value.limitedRuntime) return
        val current = mutableState.value
        val serverId = current.serverId ?: return
        if (current.isLoadingResources) return
        viewModelScope.launch {
            mutableState.update { it.copy(isLoadingResources = true) }
            val cwd = current.cwd.takeIf(String::isNotBlank)
            val result = loadInputResources(
                repository = repository,
                serverId = serverId,
                cwd = cwd,
                forceRefresh = forceRefresh,
            )
            if (mutableState.value.cwd != current.cwd) return@launch
            mutableState.update {
                it.copy(
                    inputResources = result.entries,
                    isLoadingResources = false,
                    errorMessage = result.failure?.toUserFacingError("无法加载输入资源"),
                )
            }
        }
    }

    fun applyDefaultModel(model: ModelOption) {
        val current = mutableState.value
        if (current.options.model != null) return
        updateOptions(
            current.options.copy(
                model = model.model,
                serviceTier = model.defaultServiceTier,
            ),
        )
    }

    fun startConversation() {
        val current = mutableState.value
        if (current.isCreatingConversation) return
        if (!current.limitedRuntime && isShellCommandInput(current.message)) {
            val command = shellCommandFromInput(current.message)
            val validationError = shellCommandBlockReason(
                message = current.message,
                attachmentCount = current.attachments.size,
                isRunning = false,
            ) ?: if (command == null) "Shell 命令不能为空" else null
            if (validationError != null) {
                showError(IllegalArgumentException(validationError))
                return
            }
            submitConversation(current, clearsEditor = true) { serverId, threadId, delivered ->
                repository.runShellCommand(serverId, threadId, requireNotNull(command))
                delivered()
            }
            return
        }
        val input = buildList {
            current.message.takeIf(String::isNotBlank)?.let { add(UserInputPart.Text(it)) }
            addAll(current.attachments.map(DraftAttachment::input))
        }
        if (input.isEmpty()) {
            showError(IllegalArgumentException("请输入任务内容"))
            return
        }
        submitConversation(current, clearsEditor = true) { serverId, threadId, delivered ->
            repository.sendMessage(serverId, threadId, input, current.options.toTurnOptions(), delivered)
        }
    }

    fun sendQuickPhrase(content: String) {
        val current = mutableState.value
        if (current.isCreatingConversation) return
        val input = quickPhraseInput(content)
        submitConversation(current, clearsEditor = false, quickPhrase = content) { serverId, threadId, _ ->
            repository.sendMessage(serverId, threadId, input, current.options.toTurnOptions())
        }
    }

    private fun submitConversation(
        submission: NewTaskUiState,
        clearsEditor: Boolean,
        quickPhrase: String? = null,
        submit: suspend (serverId: String, threadId: String, delivered: suspend () -> Unit) -> Unit,
    ) {
        val serverId = submission.serverId ?: return
        if (submission.restoring) return
        if (submission.cwd.isBlank()) {
            showError(IllegalArgumentException("请选择项目"))
            return
        }

        mutableState.update { it.copy(isCreatingConversation = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val threadId = pendingFirstSend?.takeIf { it.matches(submission, quickPhrase) }?.threadId ?: runSuspendCatching {
                    repository.startConversation(serverId, submission.cwd, submission.options, submission.projectId)
                }.onFailure(::showError).getOrNull() ?: return@launch
                pendingFirstSend = PendingFirstSend(serverId, submission.cwd, submission.options, quickPhrase, threadId, submission.projectId)

                // Before dispatch, transfer ownership to the actual thread so recovery never
                // starts another thread for the same project draft.
                val transferred = if (clearsEditor) {
                    val draft = ConversationDraft.Thread(
                        serverId = serverId, threadId = threadId, threadTitle = submission.conversationTitle(),
                        message = submission.message, cwd = submission.cwd, options = submission.options.toTurnOptions(),
                        attachments = submission.attachments, updatedAtMillis = System.currentTimeMillis(),
                        revision = newDraftRevision(),
                    )
                    runSuspendCatching {
                        draftRepository.save(draft)
                        draftRepository.delete(requireNotNull(draftKey))
                    }.onFailure(::showError).getOrNull() ?: return@launch
                    mutableState.update { it.copy(message = "", attachments = emptyList()) }
                    draft
                } else null
                val result = runSuspendCatching {
                    submit(serverId, threadId) {
                        if (transferred != null) draftRepository.deleteIfRevision(transferred.key, transferred.revision)
                    }
                }
                if (result.isSuccess || transferred != null) {
                    pendingFirstSend = null
                    mutableEvents.send(NewTaskEvent.OpenConversation(serverId, threadId))
                } else {
                    showError(requireNotNull(result.exceptionOrNull()))
                }
            } finally {
                mutableState.update { it.copy(isCreatingConversation = false) }
            }
        }
    }

    fun clearError() {
        mutableState.update { it.copy(errorMessage = null) }
    }

    private fun updateEditor(transform: (NewTaskUiState) -> NewTaskUiState) {
        if (mutableState.value.isCreatingConversation) return
        if (state.value.restoring) return
        pendingFirstSend = null
        val old = state.value
        mutableState.update(transform)
        val next = state.value
        if (old.message.isNotBlank() || old.attachments.isNotEmpty() ||
            next.message.isNotBlank() || next.attachments.isNotEmpty()) {
            draftKey?.let { draftRepository.schedule(next.storedProjectDraft(it)) }
        }
    }

    private fun showError(error: Throwable) {
        mutableState.update { it.copy(errorMessage = error.toUserFacingError()) }
    }

    companion object {
        fun factory(
            repository: AgentRepository,
            draftRepository: DraftRepository,
            serverId: String?,
            initialCwd: String?,
            initialProjectId: String? = null,
            initialDraftId: String? = null,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                NewTaskViewModel(repository, draftRepository, serverId, initialCwd, initialProjectId, initialDraftId)
            }
        }
    }
}

private fun NewTaskUiState.conversationTitle(): String = message.lineSequence()
    .map(String::trim)
    .firstOrNull(String::isNotEmpty)
    ?.take(72)
    ?: "附件任务"

private fun ThreadOptions.toTurnOptions(): TurnOptions = TurnOptions(
    model = model,
    serviceTier = serviceTier,
    personality = personality,
    approvalPolicy = approvalPolicy,
    approvalsReviewer = approvalsReviewer,
    sandboxMode = sandboxMode,
)
