package com.tapmyagent.android.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class AgyDeliveryTest {
    private val store = object : ReceiptStore {
        var ticket: PendingDelivery? = null
        override fun read(key: String) = ticket
        override fun write(key: String, value: PendingDelivery?) { ticket = value }
    }

    @Test fun confirmedDesktopReceiptRetriesOnlyCleanup() = runTest {
        val failure = runCatching {
            AgyDelivery(store).submit("s", "t", "rev", "text", false, { error("cleanup") }) { _, _ -> "confirmed" }
        }
        assertTrue(failure.isFailure)
        assertEquals(true, store.ticket?.confirmed)
        AgyDelivery(store).submit("s", "t", null, "text", true) { _, _ -> error("unexpected RPC") }
        assertNull(store.ticket)
    }

    @Test fun lostReplyAndRestartOnlyCheckOriginalId() = runTest {
        var sent = 0
        val failure = runCatching {
            AgyDelivery(store).submit("s","t","rev","您好",false) { method, _ ->
                assertEquals("agy/continue", method)
                sent++
                throw IOException()
            }
        }
        assertTrue(failure.isFailure)
        val ticket = requireNotNull(store.ticket)
        AgyDelivery(store).submit("s","t",null,"您好",true) { method, params ->
            assertEquals("agy/receipt", method)
            assertFalse(params.containsKey("text"))
            assertTrue(params.toString().contains(ticket.clientId))
            "confirmed"
        }
        assertNull(store.ticket)
        assertEquals(1, sent)
    }

    @Test fun pendingCannotSendEditedDraftOrClearIt() = runTest {
        val delivery = AgyDelivery(store)
        assertTrue(runCatching {
            delivery.submit("s","t","rev","one",false) { _, _ -> "submitted" }
        }.isFailure)
        assertNotNull(store.ticket)
        assertTrue(runCatching {
            delivery.submit("s","t","rev","two",false) { method, _ ->
                assertEquals("agy/receipt",method)
                "confirmed"
            }
        }.isFailure)
        assertNull(store.ticket)
    }

    @Test fun conflictOrOfflineKeepsDraftAndReleasesTicket() = runTest {
        for (status in listOf("offline","conflict","busy","cancelled")) {
            assertTrue(runCatching {
                AgyDelivery(store).submit("s","t","rev","消息",false) { _, _ -> status }
            }.isFailure)
            assertNull(store.ticket)
        }
    }

    @Test fun invalidTextAndMissingRevisionNeverSubmit() = runTest {
        for ((text,revision) in listOf(" " to "r","中".repeat(2800) to "r","test" to null)) {
            assertTrue(runCatching {
                AgyDelivery(store).submit("s","t",revision,text,false) { _, _ -> throw AssertionError() }
            }.isFailure)
        }
    }
}
