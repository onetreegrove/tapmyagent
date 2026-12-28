package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.AppServerApi
import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.ProtocolException
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

internal sealed interface BackgroundTerminalChange {
    data class Upsert(val terminal: BackgroundTerminal) : BackgroundTerminalChange
    data class Remove(val itemId: String? = null, val processId: String? = null) :
        BackgroundTerminalChange
}

internal suspend fun loadAllBackgroundTerminals(
    api: AppServerApi,
    threadId: String,
): List<BackgroundTerminal> {
    val terminals = mutableListOf<BackgroundTerminal>()
    val observedAtMillis = System.currentTimeMillis()
    var cursor: String? = null
    do {
        val page = ProtocolMapper.backgroundTerminalPage(
            response = api.listBackgroundTerminals(threadId, cursor),
            observedAtMillis = observedAtMillis,
        )
        terminals += page.data
        if (page.nextCursor != null && page.nextCursor == cursor) {
            throw ProtocolException("thread/backgroundTerminals/list 返回了未推进的游标")
        }
        cursor = page.nextCursor
    } while (cursor != null)
    return terminals
}

internal fun ConversationEvent.backgroundTerminalChange(): BackgroundTerminalChange? =
    when (this) {
        is ConversationEvent.ItemUpserted -> {
            val command = item as? ConversationItem.CommandExecution ?: return null
            if (isActive && command.status == ActivityStatus.IN_PROGRESS && command.processId != null) {
                BackgroundTerminalChange.Upsert(
                    BackgroundTerminal(
                        itemId = command.id,
                        processId = command.processId,
                        command = command.command,
                        cwd = command.cwd,
                        observedAtMillis = System.currentTimeMillis(),
                    ),
                )
            } else if (!isActive) {
                BackgroundTerminalChange.Remove(itemId = command.id)
            } else {
                null
            }
        }

        else -> null
    }

internal fun ConversationState.applyBackgroundTerminalChange(
    change: BackgroundTerminalChange,
): ConversationState = when (change) {
    is BackgroundTerminalChange.Upsert -> {
        val observedAtMillis = backgroundTerminals
            .firstOrNull { it.processId == change.terminal.processId }
            ?.observedAtMillis
            ?: change.terminal.observedAtMillis
        copy(
            backgroundTerminals = backgroundTerminals
                .filterNot {
                    it.itemId == change.terminal.itemId ||
                        it.processId == change.terminal.processId
                } + change.terminal.copy(observedAtMillis = observedAtMillis),
            backgroundTerminalsError = null,
        )
    }

    is BackgroundTerminalChange.Remove -> copy(
        backgroundTerminals = backgroundTerminals.filterNot {
            it.itemId == change.itemId || it.processId == change.processId
        },
    )
}

internal class BackgroundTerminalRefreshBuffer {
    val changes = mutableListOf<BackgroundTerminalChange>()
    var accepting = true
}


internal class BackgroundTerminalSync<K : Any> {
    val buffers = ConcurrentHashMap<K, BackgroundTerminalRefreshBuffer>()

    fun beginBackgroundTerminalRefresh(key: K): BackgroundTerminalRefreshBuffer {
        val buffer = BackgroundTerminalRefreshBuffer()
        buffers.put(key, buffer)?.let { previous ->
            synchronized(previous) { previous.accepting = false }
        }
        return buffer
    }

    fun completeBackgroundTerminalRefresh(
        key: K,
        state: MutableStateFlow<ConversationState>,
        buffer: BackgroundTerminalRefreshBuffer,
        result: Result<List<BackgroundTerminal>>,
    ) {
        synchronized(buffer) {
            if (!buffer.accepting) return
            state.update { current ->
                val refreshed = result.fold(
                    onSuccess = { terminals ->
                        val observedAtByProcess = current.backgroundTerminals.associate {
                            it.processId to it.observedAtMillis
                        }
                        current.copy(
                            backgroundTerminals = terminals.map { terminal ->
                                terminal.copy(
                                    observedAtMillis = observedAtByProcess[terminal.processId]
                                        ?: terminal.observedAtMillis,
                                )
                            },
                            backgroundTerminalsLoaded = true,
                            backgroundTerminalsError = null,
                        )
                    },
                    onFailure = { error ->
                        current.copy(
                            backgroundTerminalsLoaded = true,
                            backgroundTerminalsError = error.toUserFacingError("无法同步运行中的命令"),
                        )
                    },
                )
                buffer.changes.fold(refreshed, ConversationState::applyBackgroundTerminalChange)
            }
            buffer.accepting = false
            buffers.remove(key, buffer)
        }
    }

    fun cancelBackgroundTerminalRefresh(
        key: K,
        buffer: BackgroundTerminalRefreshBuffer,
    ) {
        synchronized(buffer) {
            buffer.accepting = false
            buffers.remove(key, buffer)
        }
    }
}
