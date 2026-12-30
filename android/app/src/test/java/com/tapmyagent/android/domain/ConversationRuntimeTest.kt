package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.ThreadTurnPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class ConversationRuntimeTest {
    @Test fun latePageAfterDisconnectCannotReplaceReconnectedCursor() = runTest {
        val runtime = ConversationRuntime()
        val key = ConversationKey("server", "thread")
        val state = MutableStateFlow(ConversationState("server", "s", "thread", "title", "/",
            history = ConversationHistory(olderTurnsCursor = "first")))
        val page = CompletableDeferred<ThreadTurnPage>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runtime.loadOlder(key, state) { page.await() }
        }
        assertTrue(state.value.history.isLoadingOlderTurns)
        runtime.disconnect("server")
        state.value = state.value.disconnected()
        runtime.loadOlder(key, state) { ThreadTurnPage(emptyList(), "new") }
        page.complete(ThreadTurnPage(emptyList(), "old"))
        assertFalse(pending.await())
        assertEquals("new", state.value.history.olderTurnsCursor)
        assertFalse(state.value.history.isLoadingOlderTurns)
    }

    @Test fun partialDesktopHistoryHasExplicitWarning() {
        val empty = kotlinx.serialization.json.JsonObject(emptyMap())
        assertNull(empty.historyWarning())
        val degraded = kotlinx.serialization.json.JsonObject(mapOf(
            "historyPartial" to kotlinx.serialization.json.JsonPrimitive(true)
        ))
        assertNotNull(degraded.historyWarning())
    }

    @Test fun staleResultsCannotCrossReconnectReleaseOrServerSwitch() {
        val runtime = ConversationRuntime()
        val a = ConversationKey("a", "same")
        val b = ConversationKey("b", "same")
        val old = AtomicLong(1)
        val other = AtomicLong(1)
        runtime.goalRevisions[a] = old
        runtime.goalRevisions[b] = other
        val queue = RuntimeQueueRefresh()
        runtime.queueRefreshes[a] = queue
        runtime.disconnect("a")
        assertFalse(runtime.isCurrent(a, old, 1))
        assertEquals(1L, queue.revision.get())
        runtime.release(a)
        runtime.goalRevisions[a] = AtomicLong(old.get())
        assertFalse(runtime.isCurrent(a, old, old.get()))
        runtime.forgetServer("a")
        assertFalse(runtime.goalRevisions.containsKey(a))
        assertTrue(runtime.isCurrent(b, other, 1))
    }
}
