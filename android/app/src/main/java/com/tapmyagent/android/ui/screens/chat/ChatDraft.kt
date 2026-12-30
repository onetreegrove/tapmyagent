package com.tapmyagent.android.ui.screens.chat

import com.tapmyagent.android.domain.ConversationDraft
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.DraftAttachment
import com.tapmyagent.android.domain.DraftRepository
import com.tapmyagent.android.domain.PermissionMode
import com.tapmyagent.android.domain.TurnOptions
import com.tapmyagent.android.domain.newDraftRevision
import com.tapmyagent.android.domain.withMode

data class ChatDraft(
    val message: String = "",
    val attachments: List<DraftAttachment> = emptyList(),
    val options: TurnOptions = TurnOptions(),
    val inputRevision: String? = null,
)

internal fun ConversationState?.defaultTurnOptions(mode: PermissionMode): TurnOptions = this?.let {
    TurnOptions(
        model = it.model,
        serviceTier = it.serviceTier,
        reasoningEffort = it.reasoningEffort,
    ).withMode(mode)
} ?: TurnOptions()

internal fun ConversationDraft.Thread.toChatDraft(
    conversation: ConversationState?,
    mode: PermissionMode = PermissionMode.INHERIT,
): ChatDraft = ChatDraft(
    message = message,
    inputRevision = inputRevision,
    attachments = attachments,
    options = if (useConversationDefaults && conversation != null) conversation.defaultTurnOptions(mode) else options,
)

internal fun ChatDraft.toStoredDraft(conversation: ConversationState, explicitOptions: Boolean): ConversationDraft.Thread =
        ConversationDraft.Thread(
            serverId = conversation.serverId,
            threadId = conversation.threadId,
            threadTitle = conversation.title,
            message = message,
            cwd = conversation.cwd,
            options = options,
            useConversationDefaults = !explicitOptions,
            inputRevision = inputRevision,
            attachments = attachments,
            updatedAtMillis = System.currentTimeMillis(),
            revision = newDraftRevision(),
        )

internal suspend fun sendStoredDraft(
    snapshot: ConversationDraft.Thread,
    drafts: DraftRepository,
    submit: suspend (onDelivered: suspend () -> Unit) -> Boolean,
): Boolean {
    // A receipt-only lookup may outlive a manually deleted draft.
    if (snapshot.message.isNotBlank() || snapshot.attachments.isNotEmpty()) drafts.save(snapshot)
    return submit { drafts.deleteIfRevision(snapshot.key, snapshot.revision) }
}

// Preserve restored selection until the new snapshot is authoritative.
internal fun reconcileRequestSelection(selected: String?, syncing: Boolean, keys: List<String>): String? =
    if (selected == null || syncing || selected in keys) selected else keys.firstOrNull()

internal fun ChatDraft.afterDesktopEnqueue(sent: ChatDraft, quickPhrase: Boolean, accepted: Boolean): ChatDraft =
    if (accepted && !quickPhrase && this == sent) copy(message = "", inputRevision = null) else this
