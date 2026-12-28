package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.AppServerApi
import com.tapmyagent.android.data.remote.ProtocolException
import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.RpcException
import com.tapmyagent.android.data.remote.ThreadSnapshot

// Only a conflict for the requested thread permits falling back to persisted history.
internal fun RpcException.isWriterConflict(threadId: String): Boolean =
    code == -32600 && message == "thread $threadId already has an active writer"

internal suspend fun AppServerApi.readLockedHistory(threadId: String): ThreadSnapshot {
    val metadata = ProtocolMapper.threadMetadata(readThread(threadId))
    if (metadata.summary.id != threadId) throw ProtocolException("会话标识与请求不一致")
    val page = ProtocolMapper.threadTurnPage(listThreadTurns(threadId))
    return metadata.copy(turns = page.data.asReversed(), olderTurnsCursor = page.nextCursor)
}

internal fun ConversationState.asLockedSnapshot(at: Long): ConversationState = copy(
    lockedSnapshotAt = at,
    needsSync = false,
    activeTurnId = null,
    isRunning = false,
    activeItemKeys = emptySet(),
    pendingRequests = emptyList(),
    plan = null,
    backgroundTerminals = emptyList(),
    backgroundTerminalsLoaded = false,
    backgroundTerminalsError = null,
    runtimeStatus = RuntimeStatus(),
    errorMessage = null,
)

internal fun ConversationState.checkWriterAvailable() {
    require(!needsSync) { "正在同步会话，请稍后再试" }
    check(lockedSnapshotAt == null) { "其他 Codex 实例正在使用此会话，请先重试加入" }
}
