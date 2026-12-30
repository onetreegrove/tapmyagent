package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.ProtocolException
import com.tapmyagent.android.data.remote.ThreadTurnPage
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex

internal data class ConversationKey(val serverId: String, val threadId: String)

internal class RuntimeQueueRefresh {
    val mutex = Mutex()
    val revision = AtomicLong()
}

/** Only a response from the same live registration may publish after a suspension. */
internal class ConversationRuntime {
    private val historyPagingMutexes = ConcurrentHashMap<ConversationKey, Mutex>()
    val subAgentMonitors = ConcurrentHashMap<ConversationKey, CopyOnWriteArraySet<SubAgentMonitor>>()
    val queueRefreshes = ConcurrentHashMap<ConversationKey, RuntimeQueueRefresh>()
    val goalRevisions = ConcurrentHashMap<ConversationKey, AtomicLong>()
    val pendingResumeGoalSnapshots = ConcurrentHashMap.newKeySet<ConversationKey>()

    fun isCurrent(key: ConversationKey, owner: AtomicLong, revision: Long) =
        goalRevisions[key] === owner && owner.get() == revision

    suspend fun loadOlder(
        key: ConversationKey,
        state: MutableStateFlow<ConversationState>,
        load: suspend (String) -> ThreadTurnPage,
    ): Boolean {
        val pagingMutex = historyPagingMutexes.computeIfAbsent(key) { Mutex() }
        return pagingMutex.withLock {
            if (historyPagingMutexes[key] !== pagingMutex) return@withLock false
            val cursor = state.value.history.olderTurnsCursor ?: return@withLock false
            state.update { current ->
                current.copy(
                    history = current.history.copy(
                        isLoadingOlderTurns = true,
                        olderTurnsError = null,
                    ),
                )
            }
            try {
                val page = load(cursor)
                if (historyPagingMutexes[key] !== pagingMutex) return@withLock false
                if (page.nextCursor != null && page.nextCursor == cursor) {
                    throw ProtocolException("thread/turns/list 返回了未推进的游标")
                }
                val olderPageTurns = page.data.asReversed()
                var inserted = false
                state.update { current ->
                    if (historyPagingMutexes[key] !== pagingMutex || current.history.olderTurnsCursor != cursor) return@update current
                    val loadedTurnIds = current.history.turns.mapTo(mutableSetOf(), ConversationTurn::id)
                    val olderTurns = olderPageTurns.filter { it.id !in loadedTurnIds }
                    inserted = olderTurns.isNotEmpty()
                    current.copy(
                        history = current.history.copy(
                            turns = olderTurns + current.history.turns,
                            olderTurnsCursor = page.nextCursor,
                            isLoadingOlderTurns = false,
                            olderTurnsError = null,
                        ),
                    )
                }
                inserted
            } catch (error: CancellationException) {
                state.update { current ->
                    if (historyPagingMutexes[key] !== pagingMutex) return@update current
                    current.copy(
                        history = current.history.copy(isLoadingOlderTurns = false),
                    )
                }
                throw error
            } catch (error: Throwable) {
                state.update { current ->
                    if (historyPagingMutexes[key] !== pagingMutex || current.history.olderTurnsCursor != cursor) {
                        current
                    } else {
                        current.copy(
                            history = current.history.copy(
                                isLoadingOlderTurns = false,
                                olderTurnsError = error.toUserFacingError("无法加载更早内容"),
                            ),
                        )
                    }
                }
                false
            }
        }
    }

    fun invalidate(key: ConversationKey) {
        historyPagingMutexes.remove(key)
        goalRevisions[key]?.incrementAndGet()
        queueRefreshes[key]?.revision?.incrementAndGet()
    }

    fun disconnect(server: String) {
        historyPagingMutexes.keys.removeIf { it.serverId == server }
        goalRevisions.forEach { (key, revision) -> if (key.serverId == server) revision.incrementAndGet() }
        queueRefreshes.forEach { (key, refresh) -> if (key.serverId == server) refresh.revision.incrementAndGet() }
        pendingResumeGoalSnapshots.removeIf { it.serverId == server }
    }

    fun release(key: ConversationKey) {
        pendingResumeGoalSnapshots.remove(key)
        historyPagingMutexes.remove(key)
        queueRefreshes.remove(key)?.revision?.incrementAndGet()
        goalRevisions.remove(key)?.incrementAndGet()
    }

    fun forgetServer(server: String) {
        disconnect(server)
        queueRefreshes.keys.removeIf { it.serverId == server }
        goalRevisions.keys.removeIf { it.serverId == server }
        subAgentMonitors.keys.filter { it.serverId == server }.forEach { key ->
            subAgentMonitors.remove(key)?.forEach(SubAgentMonitor::close)
        }
    }
}

internal fun ConversationState.disconnected() = copy(
    history = history.copy(isLoadingOlderTurns = false),
    runtimeStatus = runtimeStatus.markStale(),
)
