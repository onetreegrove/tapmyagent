package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.AppServerApi
import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.ProtocolException
import com.tapmyagent.android.data.remote.ThreadSnapshot
import kotlinx.serialization.json.put

internal suspend fun loadAllTurnItems(
    api: AppServerApi,
    threadId: String,
    turnId: String,
    buffer: ConversationEventBuffer? = null,
): List<ConversationItem> {
    val items = mutableListOf<ConversationItem>()
    var cursor: String? = null
    do {
        val boundary = buffer?.let { synchronized(it) { it.events.size } } ?: 0
        val page = ProtocolMapper.threadItemPage(
            response = api.listThreadItems(threadId, turnId, cursor),
            expectedTurnId = turnId,
        )
        page.data.forEach { buffer?.readBoundaries?.put(it.key, boundary) }
        items += page.data
        if (page.nextCursor != null && page.nextCursor == cursor) {
            throw ProtocolException("thread/items/list 返回了未推进的游标")
        }
        cursor = page.nextCursor
    } while (cursor != null)
    return items
}

internal fun ThreadSnapshot.toConversationState(
    profile: ServerProfile,
): ConversationState {
    return ConversationState(
        serverId = profile.id,
        serverName = profile.name,
        threadId = summary.id,
        title = summary.title,
        cwd = summary.cwd,
        parentThreadId = summary.parentThreadId,
        agentNickname = summary.agentNickname,
        agentRole = summary.agentRole,
        canAcceptDirectInput = summary.canAcceptDirectInput,
        history = ConversationHistory(
            turns = turns,
            olderTurnsCursor = olderTurnsCursor,
        ),
        activeTurnId = turns.lastOrNull { it.status == ConversationTurnStatus.IN_PROGRESS }?.id,
        isRunning = summary.status == ThreadRuntimeStatus.ACTIVE,
        model = model,
        serviceTier = serviceTier,
        reasoningEffort = reasoningEffort,
        approvalPolicy = approvalPolicy,
        approvalsReviewer = approvalsReviewer,
        sandbox = sandbox,
    )
}
