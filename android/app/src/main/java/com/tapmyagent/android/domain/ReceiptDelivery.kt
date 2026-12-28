package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.AppServerConnection
import com.tapmyagent.android.data.remote.requiredString
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal suspend fun AppServerConnection.receiptRequest(method: String, params: JsonObject): String {
    require(capabilities?.receipts == true) { "引擎不支持消息回执" }
    return request(method, params).jsonObject.requiredString("status")
}

// One persistent ticket per conversation. A restored ticket may only query its status.
internal class ReceiptDelivery(private val store: ReceiptStore) {
    private val locks = ConversationLocks<String>()
    private fun key(server: String, thread: String) = "receipt:" + deliveryKey(server, thread, emptyList())
    fun pending(server: String, thread: String) = store.read(key(server, thread)) != null

    suspend fun submit(
        server: String, thread: String, revision: String?, message: String, checkOnly: Boolean,
        onDelivered: suspend () -> Unit = {},
        request: suspend (String, JsonObject) -> String,
    ) = locks.withLock(key(server, thread)) {
        val key = key(server, thread)
        val text = message.trim()
        val fingerprint = deliveryKey(server, thread, listOf(UserInputPart.Text(text)))
        val prior = store.read(key)
        require(!checkOnly || prior != null) { "没有待核对消息" }
        if (prior == null) {
            require(!revision.isNullOrBlank()) { "请先同步会话" }
            require(text.isNotEmpty() && '\u0000' !in text && text.toByteArray().size <= 8192) {
                "仅支持 8192 字节以内的纯文本"
            }
        }
        val ticket = prior ?: PendingDelivery(UUID.randomUUID().toString(), fingerprint)
        if (prior == null) store.write(key, ticket)
        suspend fun rpc(send: Boolean) = request(if (send) "message/submit" else "message/receipt", buildJsonObject {
            put("threadId", thread)
            put("clientId", ticket.clientId)
            if (send) {
                put("revision", revision)
                put("text", text)
            }
        })
        val status = if (ticket.confirmed) "confirmed" else try {
            var result = rpc(prior == null)
            var remaining = if (prior == null) 12 else 2
            while (result in listOf("sending", "submitted", "unknown") && remaining-- > 0) {
                delay(750)
                result = rpc(false)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "unknown"
        }
        if (status in listOf("conflict", "cancelled", "offline", "busy")) store.write(key, null)
        when (status) {
            "confirmed" -> {
                if (ticket.turnId != fingerprint) {
                    store.write(key, null)
                    throw IllegalArgumentException("上一条已送达，已保留当前草稿")
                }
                store.write(key, ticket.copy(confirmed = true))
                onDelivered()
                store.write(key, null)
            }
            "conflict" -> throw IllegalArgumentException("会话已变化，未发送。请核对最新记录后再发送")
            "cancelled" -> throw IllegalArgumentException("网关未收到原消息，草稿已保留")
            "offline" -> throw IllegalArgumentException("桌面扩展离线，未发送")
            "busy" -> throw IllegalArgumentException("该会话有未确认的消息，请先在 Mac 核对")
            "submitted" -> throw IllegalArgumentException("已提交，等待桌面记录。请稍后核对")
            else -> throw IllegalArgumentException("发送结果待核对，未自动重发")
        }
    }
}
