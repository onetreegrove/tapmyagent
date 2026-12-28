package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.PayloadTooLargeException
import com.tapmyagent.android.data.remote.checkInputSize
import com.tapmyagent.android.data.remote.RpcException
import com.tapmyagent.android.data.remote.ThreadTurnPage
import com.tapmyagent.android.data.remote.toWire
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class PendingDelivery(val clientId: String, val turnId: String?, val confirmed: Boolean = false)

internal interface ReceiptStore {
    fun read(key: String): PendingDelivery?
    fun write(key: String, value: PendingDelivery?)
}

internal data class ResendPrompt(val title: String, val answer: CompletableDeferred<Boolean>)

internal fun deliveryKey(server: String, thread: String, input: List<UserInputPart>): String {
    input.checkInputSize()
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("$server\u0000$thread\u0000".toByteArray())
    input.forEach { part ->
        val bytes = listOf(part).toWire().toString().toByteArray()
        digest.update(bytes)
        digest.update(0.toByte())
    }
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
}

internal fun Iterable<ConversationItem>.containsClientMessage(id: String) =
    any { it is ConversationItem.UserMessage && it.clientId == id }

// Bound work on a slow VPN. Absence from the summaries still requires a human decision.
internal suspend fun findReceipt(clientId: String, load: suspend (String?) -> ThreadTurnPage): Boolean {
    var cursor: String? = null
    val seen = mutableSetOf<String>()
    repeat(8) {
        val page = load(cursor)
        if (page.data.any { it.items.containsClientMessage(clientId) }) return true
        val next = page.nextCursor ?: return false
        require(seen.add(next)) { "历史分页异常，暂时无法确认消息是否送达" }
        cursor = next
    }
    return false
}

// A lost RPC response is not proof of a failed submission. Keep a receipt across
// process death. Only an exact client id is evidence of delivery.
internal class MessageDelivery(private val store: ReceiptStore) {
    private val prompts = Mutex()
    private val pending = MutableStateFlow<ResendPrompt?>(null)
    val prompt = pending.asStateFlow()
    private val locks = ConversationLocks<String>()

    private suspend fun finish(key: String, ticket: PendingDelivery, onDelivered: suspend () -> Unit) {
        // Acknowledge durably before removing the matching draft. If cleanup fails, retry only cleanup.
        if (!ticket.confirmed) store.write(key, ticket.copy(confirmed = true))
        onDelivered()
        store.write(key, null)
    }

    suspend fun submit(
        key: String,
        title: String,
        turnId: String?,
        received: suspend (PendingDelivery) -> Boolean,
        onDelivered: suspend () -> Unit = {},
        send: suspend (String) -> Unit,
    ) = locks.withLock(key) {
        val prior = store.read(key)
        if (prior != null) {
            if (prior.confirmed || received(prior)) {
                finish(key, prior, onDelivered)
                return@withLock
            }
            require(prior.turnId == turnId) { "回合已变化，上次发送结果未确认。请核对历史后修改消息再发送。" }
            val confirmed = prompts.withLock {
                val answer = CompletableDeferred<Boolean>()
                pending.value = ResendPrompt(title, answer)
                try { answer.await() } finally { pending.value = null }
            }
            require(confirmed) { "已取消重发，原消息可能已送达" }
            if (received(prior)) {
                finish(key, prior, onDelivered)
                return@withLock
            }
        }
        val ticket = prior ?: PendingDelivery(UUID.randomUUID().toString(), turnId)
        store.write(key, ticket)
        try {
            send(ticket.clientId)
        } catch (error: PayloadTooLargeException) {
            if (prior == null) store.write(key, null)
            throw error
        } catch (error: RpcException) {
            if (prior == null) store.write(key, null)
            throw error
        }
        finish(key, ticket, onDelivered)
    }
}
