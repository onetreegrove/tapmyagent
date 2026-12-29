package com.tapmyagent.android.domain

import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.data.remote.AppServerConnection
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class DesktopMessage(
    val text: String,
    val model: String?,
    val revision: String?,
    val id: String = UUID.randomUUID().toString(),
    val started: Boolean = false,
    val delivered: Boolean = false,
    val error: String? = null,
    val priorUser: String? = null,
) {
    fun result(status: String): DesktopMessage = when (status) {
        "confirmed" -> copy(delivered = true)
        "conflict" -> copy(error = "会话或模型已变化，未发送")
        "offline" -> copy(error = "桌面离线，未发送")
        "busy" -> copy(error = "桌面仍有待确认消息，未发送")
        "cancelled" -> copy(error = "网关未收到消息")
        else -> this
    }
}

// The encrypted list is the write-ahead record. After a restart a started item
// is only queried, never submitted again, even when the first RPC timed out.
internal class DesktopOutbox(
    private val scope: CoroutineScope,
    private val load: suspend () -> String?,
    private val save: suspend (String) -> Boolean,
    private val open: suspend () -> StateFlow<ConversationState>,
    private val release: () -> Unit,
    private val request: suspend (DesktopMessage, Boolean) -> String,
) {
    private val mutex = Mutex()
    private val entries = MutableStateFlow<List<DesktopMessage>>(emptyList())
    val messages: StateFlow<List<DesktopMessage>> = entries
    val warning = MutableStateFlow<String?>(null)
    private var restored = false
    private var worker: Job? = null

    fun stop() { worker?.cancel() }

    suspend fun restore() = mutex.withLock {
        if (!restored) {
            entries.value = load()?.let { Json.decodeFromString<List<DesktopMessage>>(it) }.orEmpty()
            restored = true
        }
        kick()
    }

    suspend fun enqueue(message: DesktopMessage) {
        require(message.text.isNotBlank() && message.text.toByteArray().size <= 8192 && '\u0000' !in message.text) {
            "仅支持 8192 字节以内的纯文本"
        }
        restore()
        mutex.withLock {
            require(entries.value.size < 20) { "本地队列已满" }
            persist(entries.value + message)
            kick()
        }
    }

    suspend fun withdraw(id: String) = mutex.withLock {
        val item = entries.value.single { it.id == id }
        check(!item.started || item.error != null) { "消息已提交，不能撤回" }
        persist(entries.value - item)
        kick()
        item
    }

    private suspend fun persist(next: List<DesktopMessage>) {
        check(save(Json.encodeToString(next))) { "无法保存本地队列" }
        entries.value = next
    }

    private fun kick() {
        if (entries.value.isEmpty() || worker?.isActive == true) return
        worker = scope.launch {
            while (true) {
                runSuspendCatching {
                    val conversation = open()
                    try { drain(conversation) } finally { release() }
                }.onFailure { warning.value = "正在等待重新连接，已提交的消息不会重发" }
                mutex.withLock {
                    if (entries.value.firstOrNull()?.error != null || entries.value.isEmpty()) {
                        worker = null
                        warning.value = null
                        return@launch
                    }
                }
                delay(3500)
            }
        }
    }

    private suspend fun drain(state: StateFlow<ConversationState>) {
        var attempts = 0
        while (true) {
            val current = state.value
            val item = entries.value.firstOrNull() ?: return
            if (item.error != null) return
            val revision = current.inputRevision
            if (item.delivered) {
                // Wait for a new writable snapshot before releasing the next queued turn.
                if (!current.needsSync && !current.isRunning && revision != null && revision != item.revision) {
                    mutex.withLock { persist(entries.value.drop(1)) }
                    attempts = 0
                } else {
                    if ((!current.needsSync && !current.desktopQueue) || (++attempts > 900 && entries.value.size == 1)) {
                        mutex.withLock { persist(entries.value.drop(1)) }
                        return
                    }
                    delay(1000)
                }
                continue
            }
            val send = !item.started
            if (send && !current.needsSync && !current.desktopQueue) {
                mutex.withLock {
                    if (entries.value.firstOrNull()?.id == item.id)
                        persist(listOf(item.result("conflict")) + entries.value.drop(1))
                }
                continue
            }
            if (send && (current.needsSync || current.isRunning || revision == null || current.isViewOnly)) {
                if (++attempts > 30) warning.value = "等待桌面空闲后再发送，可移回输入框"
                delay(1000)
                continue
            }
            val ticket = if (send) mutex.withLock {
                if (entries.value.firstOrNull()?.id != item.id) return@withLock null
                val next = if (item.revision != null && revision != item.revision) item.result("conflict")
                    else item.copy(started = true, revision = revision,
                    priorUser = current.items.lastOrNull { it is ConversationItem.UserMessage }?.id)
                persist(listOf(next) + entries.value.drop(1))
                next
            } else item
            if (ticket == null || ticket.error != null) continue
            val result = ticket.result(request(ticket, send))
            warning.value = null
            if (result != ticket) {
                mutex.withLock { persist(listOf(result) + entries.value.drop(1)) }
                attempts = 0
            } else {
                attempts++
                if (attempts > 20) warning.value = "等待桌面确认 · 将自动查询，不会重发"
                delay(if (attempts < 12) 650L else 3500L)
            }
        }
    }
}

internal suspend fun AppServerConnection.desktopRequest(threadId: String, message: DesktopMessage, send: Boolean) =
    receiptRequest(if (send) "message/submit" else "message/receipt", buildJsonObject {
        put("threadId", threadId)
        put("clientId", message.id)
        if (send) {
            put("revision", message.revision)
            put("text", message.text)
            message.model?.let { put("model", it) }
        }
    })
