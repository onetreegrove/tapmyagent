package com.hebo.codex.ui.agy

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hebo.codex.data.local.CredentialCipher
import com.hebo.codex.data.local.EncryptedCredential
import com.hebo.codex.data.remote.AppServerWebSocket
import com.hebo.codex.data.remote.AppServerWebSocketListener
import com.hebo.codex.data.remote.JavaWebSocketAppServerWebSocketFactory
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val AGY_ENDPOINT = "wss://10.130.0.141:8392"
internal val agyJson = Json { ignoreUnknownKeys = true }

@Serializable internal data class AgyItem(val id: String, val role: String, val text: String)
@Serializable internal data class AgySession(val id: String, val title: String, val updated: String)
@Serializable internal data class AgyValue(val value: String, val name: String)
@Serializable internal data class AgyChoice(val id: String, val current: String, val values: List<AgyValue>)
@Serializable internal data class AgyDecision(val id: String, val kind: String, val name: String)
@Serializable internal data class AgyPermission(
    val key: String, val title: String, val detail: String, val options: List<AgyDecision>,
)
@Serializable internal data class AgySnapshot(
    val protocol: Int, val cwd: String, val session: String,
    val choices: List<AgyChoice>, val items: List<AgyItem>, val sessions: List<AgySession>,
    val permissions: List<AgyPermission>, val running: Boolean, val busy: Boolean,
    val receipt: String, val error: String, val stopped: Boolean, val truncated: Boolean = false,
) {
    val idle get() = !busy && !running && !stopped
}

internal fun decodeAgy(raw: String) = agyJson.decodeFromString<AgySnapshot>(raw).also {
    require(it.protocol == 1 && it.cwd.startsWith("/"))
}

internal fun AgySnapshot.command(
    op: String, key: String = "", value: String = "", receipt: String = "",
): String {
    require(!busy && !stopped)
    when (op) {
        "new", "refresh" -> require(idle)
        "load" -> require(idle && sessions.any { it.id == value })
        "choose" -> require(idle && choices.any { c -> c.id == key && c.values.any { it.value == value } })
        "permission" -> require(running && permissions.any { p -> p.key == key && p.options.any { it.id == value } })
        "cancel" -> require(running)
        "send" -> require(idle && session.isNotEmpty() && value.isNotBlank() && value.length <= 20000 && receipt.isNotEmpty())
        else -> error("未知操作")
    }
    return buildJsonObject {
        put("session", session)
        put("op", op)
        when (op) {
            "send" -> { put("text", value); put("receipt", receipt) }
            "load" -> put("id", value)
            "choose", "permission" -> { put("key", key); put("value", value) }
        }
    }.toString()
}

internal data class AgyUi(
    val remote: AgySnapshot? = null,
    val draft: String = "",
    val saved: Boolean = false,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val pending: Boolean = false,
    val notice: String = "",
)

internal class AgyViewModel(app: Application) : AndroidViewModel(app), AppServerWebSocketListener {
    private val prefs = app.getSharedPreferences("agy", Context.MODE_PRIVATE)
    private val cipher = CredentialCipher()
    private val mutable = MutableStateFlow(AgyUi(saved = prefs.contains("token")))
    val ui = mutable.asStateFlow()
    private var state: AgyUi
        get() = mutable.value
        set(value) { mutable.value = value }
    private var socket: AppServerWebSocket? = null
    private var watchdog: Job? = null
    private var connectJob: Job? = null
    private var pendingReceipt = ""
    private var candidate = ""
    private var retry: Job? = null
    private var attempts = 0

    init { if (state.saved) connect("") }

    fun edit(text: String) { if (!state.pending) {
            if (text != state.draft) pendingReceipt = ""
            state = state.copy(draft = text)
        } }

    fun connect(token: String, automatic: Boolean = false) {
        retry?.cancel()
        connectJob?.cancel()
        if (!automatic) attempts = 0
        closeSocket()
        state = state.copy(connecting = true, connected = false, notice = "", pending = false)
        connectJob = viewModelScope.launch {
            try {
                val key = withContext(Dispatchers.IO) {
                    token.trim().ifEmpty {
                        val encoded = requireNotNull(prefs.getString("token", null))
                        cipher.decrypt(agyJson.decodeFromString<EncryptedCredential>(encoded))
                    }
                }
                require(key.matches(Regex("[a-f0-9]{64}")))
                candidate = if (token.isBlank()) "" else key
                val ws = JavaWebSocketAppServerWebSocketFactory(AGY_ENDPOINT, key).create(this@AgyViewModel)
                socket = ws
                ws.start()
                watch(ws)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                closeSocket()
                state = state.copy(connecting = false, notice = "无法连接，请重新粘贴项目令牌并检查网络。")
            }
        }
    }

    fun forget() {
        retry?.cancel()
        connectJob?.cancel()
        closeSocket()
        prefs.edit().remove("token").apply()
        candidate = ""
        pendingReceipt = ""
        state = AgyUi()
    }

    fun request(op: String, key: String = "", value: String = "") {
        val remote = state.remote ?: return
        val ws = socket ?: return
        if (!state.connected || state.pending) return
        val receipt = if (op == "send") UUID.randomUUID().toString() else ""
        val command = runCatching { remote.command(op, key, value, receipt) }.getOrNull() ?: return
        if (op == "send") pendingReceipt = receipt
        if (!ws.send(command)) {
            lost(ws, "连接已断开，请核对会话。")
            return
        }
        state = state.copy(pending = true, notice = "")
        watch(ws)
    }

    private fun watch(ws: AppServerWebSocket) {
        watchdog?.cancel()
        watchdog = viewModelScope.launch {
            delay(16000)
            lost(ws, "桥接响应超时，请核对会话。")
        }
    }

    private fun closeSocket() {
        watchdog?.cancel()
        val old = socket
        socket = null
        old?.cancel()
    }

    private fun lost(ws: AppServerWebSocket, reason: String, recover: Boolean = true) {
        if (socket !== ws) return
        closeSocket()
        val again = recover && state.saved && candidate.isEmpty() && attempts < 4
        val wait = 1 shl attempts
        state = state.copy(connected = false, connecting = false, pending = false,
            notice = reason + (if (again) " ${wait} 秒后重连。" else ""))
        if (again) {
            attempts++
            retry = viewModelScope.launch { delay(wait * 1000L); connect("", automatic = true) }
        }
    }

    override fun onMessage(webSocket: AppServerWebSocket, text: String) {
        val next = runCatching { decodeAgy(text) }.getOrNull()
        viewModelScope.launch {
            if (socket !== webSocket) return@launch
            if (next == null) {
                lost(webSocket, "桥接版本不匹配，请更新 Mac 端。", false)
                return@launch
            }
            var warning = ""
            if (candidate.isNotEmpty()) {
                val key = candidate
                candidate = ""
                runCatching {
                    val encoded = agyJson.encodeToString(cipher.encrypt(key))
                    prefs.edit().putString("token", encoded).apply()
                }.onFailure { warning = "无法保存令牌，下次需重新输入。" }
            }
            watchdog?.cancel()
            attempts = 0
            val changed = state.remote?.session != next.session || state.remote?.cwd != next.cwd
            val accepted = pendingReceipt.isNotEmpty() && pendingReceipt == next.receipt
            if (pendingReceipt.isNotEmpty() && !accepted && !changed && !state.connected) {
                warning = "上次发送未确认，请先核对会话，再决定是否重发。"
            }
            if (accepted || changed || next.error.isNotBlank()) pendingReceipt = ""
            state = AgyUi(remote = next, saved = prefs.contains("token"), connected = true,
                draft = if (accepted || changed) "" else state.draft, notice = warning)
        }
    }

    override fun onOpen(webSocket: AppServerWebSocket) = Unit
    override fun onBinaryMessage(webSocket: AppServerWebSocket) {
        viewModelScope.launch { lost(webSocket, "桥接协议错误。", false) }
    }
    override fun onClosed(webSocket: AppServerWebSocket, code: Int, reason: String) {
        viewModelScope.launch {
            when {
                code == 4001 -> lost(webSocket, "另一台设备已接入。", false)
                code == 1002 && reason.startsWith("Invalid status code received: 401") ->
                    lost(webSocket, "项目令牌错误，请在 Mac 上重新复制。", false)
                else -> lost(webSocket, "连接已关闭。")
            }
        }
    }
    override fun onFailure(webSocket: AppServerWebSocket, error: Throwable, statusCode: Int?) {
        viewModelScope.launch {
            when {
                statusCode == 401 -> lost(webSocket, "项目令牌错误，请在 Mac 上重新复制。", false)
                error is SSLException -> lost(webSocket, "证书校验失败，请检查 Mac 共享证书。", false)
                else -> lost(webSocket, "无法连接，请检查 VPN 和 Mac 上的 AGY 窗口。")
            }
        }
    }
    override fun onCleared() { closeSocket() }
}
