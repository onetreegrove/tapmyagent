package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WriterConflictTest {
    private val state = ConversationState("mac", "Mac", "t1", "project", "/src")

    @Test
    fun onlyFallBackOnTheRightThreadAndError() {
        val message = "thread t1 already has an active writer"
        assertTrue(RpcException(-32600, message, null).isWriterConflict("t1"))
        assertFalse(RpcException(-32600, message, null).isWriterConflict("other"))
        assertFalse(RpcException(-32603, message, null).isWriterConflict("t1"))
        assertFalse(RpcException(-32600, "modelProviderMismatch", null).isWriterConflict("t1"))
    }

    @Test
    fun lockClearsLiveControlsButRetainsHistory() {
        val active = state.reduceConversationEvent(ConversationEvent.TurnStarted("turn"))
        val snapshot = active.asLockedSnapshot(100)
        assertTrue(snapshot.isViewOnly)
        assertFalse(snapshot.isRunning)
        assertNull(snapshot.activeTurnId)
        assertEquals(active.history, snapshot.history)
        assertThrows(IllegalStateException::class.java) { snapshot.checkWriterAvailable() }
    }

    @Test
    fun refreshStaysReadOnlyUntilResumeSucceeds() {
        val locked = state.asLockedSnapshot(100)
        val next = locked.withRefreshedConversation(state.asLockedSnapshot(200))
        assertEquals(200L, next.lockedSnapshotAt)
        val writable = next.withRefreshedConversation(state)
        assertFalse(writable.isViewOnly)
        writable.checkWriterAvailable()
        val child = next.withRefreshedConversation(state.copy(canAcceptDirectInput = false))
        assertTrue(child.isViewOnly)
        assertNull(child.lockedSnapshotAt)
    }
}
