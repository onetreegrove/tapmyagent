package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.ConnectionException
import com.tapmyagent.android.data.remote.isTransientConnectionFailure
import com.tapmyagent.android.canRecover
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TakeoverTest {
    private val base = ConversationState("mac", "Mac", "t", "demo", "/app")
    private val done = ConversationEvent.TurnCompleted("A", ConversationTurnStatus.COMPLETED, null)
    private val ask = PendingServerRequest.Questions("r", "i", "B", emptyList(), null, 0L)
    private val running = base.reduceConversationEvent(ConversationEvent.TurnStarted("A"))
        .reduceConversationEvent(done).reduceConversationEvent(ConversationEvent.TurnStarted("B"))
        .copy(plan = ActiveTurnPlan("B", "build", emptyList()), pendingRequests = listOf(ask))

    @Test fun staleCompletionKeepsNewTurnAndRequests() {
        assertFalse(running.isCurrentCompletion(done))
        assertEquals(running, running.reduceConversationEvent(done))
        assertTrue(running.reduceConversationEvent(done).requiresRuntimeRetention)
    }

    @Test fun closeStopsLocalControls() {
        val closed = running.reduceConversationEvent(ConversationEvent.Closed(ConversationNotice("n", "closed")))
        assertFalse(closed.requiresRuntimeRetention)
        assertNull(closed.plan)
        assertTrue(closed.isViewOnly)
    }

    @Test fun interruptionAndFailureWithoutErrorAreNotSuccess() {
        assertEquals("任务已中断", done.copy(status = ConversationTurnStatus.INTERRUPTED).resultMessage(false, false))
        assertTrue(done.copy(status = ConversationTurnStatus.FAILED).resultMessage(false, false).contains("失败"))
        assertTrue(done.resultMessage(false, false).contains("已完成"))
    }

    @Test fun refreshKeepsIdenticalTextAfterSnapshotBoundaryAndUnknownItems() {
        val item = ConversationItem.AgentMessage("m", "B", "已收到")
        val delta = ConversationEvent.ItemChanged("item/agentMessage/delta", "B", "m", true) {
            (it as ConversationItem.AgentMessage).copy(text = it.text + "收到")
        }
        val other = delta.copy(itemId = "other")
        val buffer = ConversationEventBuffer()
        buffer.events.addAll(listOf(other, delta, delta))
        buffer.readBoundaries[item.key] = 2
        buffer.reconcileSnapshot(listOf(ConversationTurn("B", ConversationTurnStatus.IN_PROGRESS, listOf(item))))
        assertEquals(listOf(other, delta), buffer.events)
    }

    @Test fun waitForSnapshotBeforeSendingAfterReconnect() {
        val stale = running.copy(needsSync = true)
        assertThrows(IllegalArgumentException::class.java) { stale.checkWriterAvailable() }
        val restored = stale.withRefreshedConversation(running)
        restored.checkWriterAvailable()
        assertFalse(restored.needsSync)
        assertEquals("B", restored.activeTurnId)
    }

    @Test fun handshakeEofRetriesWithoutRetryingTrustOrAuthorizationFailures() {
        fun handshake(cause: Throwable) = SSLHandshakeException("closed").apply { initCause(cause) }
        val eof = handshake(java.io.EOFException())
        assertTrue(ConnectionException("lost", eof).isTransientConnectionFailure())
        assertFalse(ConnectionException("denied", eof, rejected = true).isTransientConnectionFailure())
        assertFalse(handshake(java.security.cert.CertificateException()).isTransientConnectionFailure())
        assertFalse(javax.net.ssl.SSLPeerUnverifiedException("identity").isTransientConnectionFailure())
        assertFalse(handshake(java.io.EOFException().apply {
            initCause(java.security.cert.CertificateException())
        }).isTransientConnectionFailure())
    }

    @Test fun onlyTransientFailuresReconnect() {
        assertTrue(ConnectionException("lost").isTransientConnectionFailure())
        assertTrue(SocketTimeoutException().isTransientConnectionFailure())
        assertFalse(ConnectionException("403", rejected = true).isTransientConnectionFailure())
        assertFalse(ConnectionException("tls", SSLHandshakeException("certificate")).isTransientConnectionFailure())
        assertTrue(ConnectionStatus.Disconnected.canRecover())
        assertFalse(ConnectionStatus.Connected.canRecover())
        assertFalse(ConnectionStatus.Failed(UserFacingError("auth")).canRecover())
    }

    private fun thread(id: String, status: ThreadRuntimeStatus = ThreadRuntimeStatus.ACTIVE) =
        ThreadSummary(id, id, id, "", "/repo", 1, 1, null, status, ThreadHistoryMode.PAGINATED)

    @Test fun taskCenterPrioritizesPendingActionsAndDeduplicates() {
        val approval = thread("a").copy(activeFlags = setOf(ThreadActiveFlag.WAITING_APPROVAL))
        val input = thread("b").copy(activeFlags = setOf(ThreadActiveFlag.WAITING_INPUT))
        val groups = taskGroups(
            listOf(thread("c"), input, approval, approval, thread("d", ThreadRuntimeStatus.IDLE),
                thread("e", ThreadRuntimeStatus.SYSTEM_ERROR), thread("f", ThreadRuntimeStatus.IDLE), thread("g", ThreadRuntimeStatus.IDLE)),
            mapOf("a" to ThreadAttentionState(ThreadAttention.RUNNING, 1),
                "d" to ThreadAttentionState(ThreadAttention.READY, 2)), pins = setOf("g"),
        )
        assertEquals(TaskGroup.entries.toList(), groups.keys.toList())
        assertEquals(listOf("a", "b", "e", "c", "d", "g"), groups.values.flatten().map { it.id })
    }

    @Test fun paginatesAndRejectsStuckCursor() = runTest {
        val seen = mutableListOf<String?>()
        collectTaskPages { seen.add(it); if (it == null) "next" else null }
        assertEquals(listOf(null, "next"), seen)
        assertTrue(runCatching { collectTaskPages { "stuck" } }.exceptionOrNull() is IllegalStateException)
    }
}
