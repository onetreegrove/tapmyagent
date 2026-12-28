package com.tapmyagent.android.ui.screens.chat

import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.FeatureEntry
import com.tapmyagent.android.domain.PermissionPreferences
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.SubAgentsState
import com.tapmyagent.android.domain.ThreadGoal
import com.tapmyagent.android.domain.UserFacingError

data class ForkRequest(val lastTurnId: String?)

sealed interface ModelListState {
    data object Idle : ModelListState

    data object Loading : ModelListState

    data class Ready(val models: List<ModelOption>) : ModelListState

    data class Failed(val error: UserFacingError) : ModelListState
}

data class ChatUiState(
    val conversation: ConversationState? = null,
    val permissions: PermissionPreferences = PermissionPreferences(),
    val subAgents: SubAgentsState = SubAgentsState(),
    val modelListState: ModelListState = ModelListState.Idle,
    val inputResources: List<FeatureEntry> = emptyList(),
    val goal: ThreadGoal? = null,
    val draft: ChatDraft = ChatDraft(),
    val connectionStatus: ConnectionStatus = ConnectionStatus.Disconnected,
    val isLoading: Boolean = true,
    val fromCache: Boolean = false,
    val retryingWriter: Boolean = false,
    val isLoadingResources: Boolean = false,
    val isSendingDraft: Boolean = false,
    val receiptPending: Boolean = false,
    val isPreparingAttachment: Boolean = false,
    val queueOperationId: String? = null,
    val queueFeedback: String? = null,
    val terminatingBackgroundProcessIds: Set<String> = emptySet(),
    val forkRequest: ForkRequest? = null,
    val screenError: UserFacingError? = null,
)

internal fun ChatUiState.shouldReopen(visible: Boolean, next: ConnectionStatus): Boolean =
    visible && connectionStatus !is ConnectionStatus.Connected && next is ConnectionStatus.Connected &&
        (conversation == null || fromCache) && !isLoading

internal fun ChatUiState.refreshedDraft(value: ConversationState, explicitOptions: Boolean): ChatDraft =
    if (explicitOptions || isSendingDraft) draft else draft.copy(options = value.defaultTurnOptions(permissions.remembered))

internal fun ChatUiState.afterSend(newTurn: Boolean, clearMessage: Boolean): ChatDraft {
    val next = if (clearMessage) ChatDraft() else draft
    return next.copy(options = if (newTurn) conversation.defaultTurnOptions(permissions.remembered) else draft.options)
}

sealed interface ChatEvent {
    data class OpenConversation(
        val threadId: String,
        val announcement: String? = null,
    ) : ChatEvent
}
