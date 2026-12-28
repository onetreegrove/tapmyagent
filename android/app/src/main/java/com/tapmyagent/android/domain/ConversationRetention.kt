package com.tapmyagent.android.domain

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keep a mutex alive until both its owner and all queued callers have left. */
internal class ConversationLocks<K : Any> {
    private class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val entries = ConcurrentHashMap<K, Entry>()

    suspend fun <T> withLock(key: K, block: suspend () -> T): T {
        val entry = checkNotNull(entries.compute(key) { _, existing ->
            (existing ?: Entry()).also { it.users++ }
        })
        try {
            return entry.mutex.withLock { block() }
        } finally {
            entries.computeIfPresent(key) { _, current ->
                current.takeIf { --it.users > 0 }
            }
        }
    }
}

internal class ConversationLeaseRegistry<K> {
    private val leaseCounts = ConcurrentHashMap<K, Int>()

    fun acquire(key: K) {
        leaseCounts.compute(key) { _, count -> (count ?: 0) + 1 }
    }

    fun release(key: K) {
        leaseCounts.computeIfPresent(key) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    fun isHeld(key: K): Boolean = leaseCounts.containsKey(key)
}

internal val ConversationState.requiresRuntimeRetention: Boolean
    get() = isRunning ||
        activeTurnId != null ||
        pendingRequests.isNotEmpty() ||
        backgroundTerminals.isNotEmpty()

internal fun ConversationState.withActiveTurnPlan(plan: ActiveTurnPlan): ConversationState =
    if (plan.turnId == activeTurnId) copy(plan = plan) else this
