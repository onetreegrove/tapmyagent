package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.RpcException
import java.net.SocketTimeoutException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class MessageDeliveryTest {
    private val store = object : ReceiptStore {
        var value: PendingDelivery? = null
        override fun read(key: String) = value
        override fun write(key: String, value: PendingDelivery?) { this.value = value }
    }

    @Test fun confirmedTicketSurvivesFailedDraftCleanup() = runTest {
        var calls = 0
        val failure = runCatching {
            MessageDelivery(store).submit("k", "test", null, { false }, { error("cleanup") }) { calls++ }
        }
        assertTrue(failure.isFailure)
        assertEquals(true, store.value?.confirmed)
        var cleaned = false
        MessageDelivery(store).submit("k", "test", null, { error("lookup") }, { cleaned = true }) { calls++ }
        assertTrue(cleaned)
        assertEquals(1, calls)
        assertNull(store.value)
    }

    @Test fun exactReceiptAfterRestartPreventsDuplicate() = runTest {
        var calls = 0
        val error = runCatching {
            MessageDelivery(store).submit("k", "test", null, { false }) {
                calls++
                throw SocketTimeoutException()
            }
        }.exceptionOrNull()
        assertTrue(error is SocketTimeoutException)
        val ticket = requireNotNull(store.value)
        MessageDelivery(store).submit("k", "test", null, { it.clientId == ticket.clientId }) { calls++ }
        assertEquals(1, calls)
        assertNull(store.value)
    }

    @Test fun unconfirmedSendNeedsConsentAndReusesId() = runTest {
        val delivery = MessageDelivery(store)
        store.value = PendingDelivery("id", "B")
        val sent = mutableListOf<String>()
        for (allow in listOf(false, true)) {
            val retry = async {
                runCatching { delivery.submit("k", "demo", "B", { false }) { sent.add(it) } }
            }
            delivery.prompt.filterNotNull().first().answer.complete(allow)
            assertEquals(allow, retry.await().isSuccess)
        }
        assertEquals(listOf("id"), sent)
        assertNull(store.value)
    }

    @Test fun lateReceiptWhilePromptIsOpenCancelsResend() = runTest {
        val delivery = MessageDelivery(store)
        store.value = PendingDelivery("id", null)
        var received = false
        val task = async { delivery.submit("k", "demo", null, { received }) { fail("duplicate") } }
        val prompt = delivery.prompt.filterNotNull().first()
        received = true
        prompt.answer.complete(true)
        task.await()
        assertNull(store.value)
    }

    @Test fun changedTurnCannotRedirectRetry() = runTest {
        store.value = PendingDelivery("id", "A")
        val error = runCatching {
            MessageDelivery(store).submit("k", "t", "B", { false }) { fail("unexpected send") }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("A", store.value?.turnId)
    }

    @Test fun rejectionDoesNotCreateAnUncertainReceipt() = runTest {
        val error = runCatching {
            MessageDelivery(store).submit("k", "t", "A", { false }) { throw RpcException(-32602, "bad", null) }
        }.exceptionOrNull()
        assertTrue(error is RpcException)
        assertNull(store.value)
    }

    @Test fun keysDistinguishHostThreadAndAttachments() {
        val input = listOf(UserInputPart.Text("hello"))
        val key = deliveryKey("s", "t", input)
        assertNotEquals(key, deliveryKey("s2", "t", input))
        assertNotEquals(key, deliveryKey("s", "t2", input))
        assertNotEquals(key, deliveryKey("s", "t", input + UserInputPart.Image("image")))
    }

    @Test fun clientIdMappedFromItemPage() {
        val page = Json.parseToJsonElement("""
            {"data":[{"turnId":"a","item":{"type":"userMessage","content":[],"id":"item","clientId":"client"}}]}
        """).jsonObject
        val items = ProtocolMapper.threadItemPage(page, "a").data
        assertTrue(items.containsClientMessage("client"))
        assertFalse(items.containsClientMessage("item"))
    }
}
