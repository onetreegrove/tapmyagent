package com.tapmyagent.android.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DesktopOutboxTest {
    private val state = MutableStateFlow(ConversationState("server","name","thread","title","/work",
        inputRevision = "r1", desktopQueue = true))
    private var disk: String? = null
    private val calls = mutableListOf<Pair<String,Boolean>>()
    private fun TestScope.box(reply: (DesktopMessage,Boolean) -> String) =
        DesktopOutbox(backgroundScope, { disk }, { disk = it; true }, { state }, {}) { msg,send ->
            calls += msg.id to send
            reply(msg,send)
        }

    @Test fun replyLossAndProcessRestartNeverSubmitTwice() = runTest {
        val first = box { _, _ -> error("interrupted") }
        val msg = DesktopMessage("one", "pro", "r1")
        first.enqueue(msg)
        runCurrent()
        first.stop()
        val next = box { _,send -> check(!send); "confirmed" }
        next.restore()
        runCurrent()
        assertEquals(listOf(msg.id to true, msg.id to false), calls)
        state.value = state.value.copy(inputRevision = "r2")
        advanceTimeBy(1200)
        assertTrue(next.messages.value.isEmpty())
    }

    @Test fun localQueueWaitsForIdleAndNewRevision() = runTest {
        val box = box { _,_ -> "confirmed" }
        state.value = state.value.copy(inputRevision = null, isRunning = true)
        val a = DesktopMessage("first", null, null)
        val b = DesktopMessage("second", null, null)
        box.enqueue(a)
        box.enqueue(b)
        advanceTimeBy(1200)
        assertTrue(calls.isEmpty())
        state.value = state.value.copy(inputRevision = "r2", isRunning = false)
        advanceTimeBy(3000)
        assertEquals(listOf(a.id to true), calls)
        assertTrue(runCatching { box.withdraw(a.id) }.isFailure)
        state.value = state.value.copy(inputRevision = "r3")
        advanceTimeBy(1000)
        assertEquals(listOf(a.id to true,b.id to true), calls)
    }

    @Test fun staleMessagesRequireUserRecoveryAndCanBeWithdrawn() = runTest {
        val box = box { _,_ -> error("should not submit") }
        val item = DesktopMessage("draft",null,"old")
        box.enqueue(item)
        runCurrent()
        assertNotNull(box.messages.value.first().error)
        assertEquals("draft",box.withdraw(item.id).text)
        assertTrue(calls.isEmpty())
        assertTrue(runCatching { box.enqueue(item.copy(text="汉".repeat(3000))) }.isFailure)
    }

    @Test fun slowReceiptKeepsPollingUntilConfirmed() = runTest {
        val msg = DesktopMessage("saved",null,"r1",started=true)
        disk = Json.encodeToString(listOf(msg))
        val box = box { _,_ -> if (calls.size < 24) "submitted" else "confirmed" }
        box.restore()
        advanceTimeBy(62000)
        assertTrue(box.messages.value.first().delivered)
        assertEquals(24, calls.size)
        assertTrue(calls.all { it == msg.id to false })
    }
}
