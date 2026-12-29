package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.ThreadHistoryMode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.EOFException
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLException

internal fun Throwable.isTransientConnectionFailure(): Boolean =
    this is IOException && generateSequence<Throwable>(this) { it.cause }.take(12).none {
        // Android Conscrypt wraps a transport EOF during handshake in SSLHandshakeException.
        // Keep all other TLS failures terminal, including certificate and identity errors.
        val earlyEof = it is SSLHandshakeException && it.cause is EOFException && it.cause?.cause == null
        (it is SSLException && !earlyEof) || it is java.security.cert.CertificateException ||
            it is ConnectionException && it.rejected || it is SshHostKeyVerificationException
    }

sealed interface ServerEvent {
    data class Notification(
        val method: String,
        val params: JsonObject,
    ) : ServerEvent

    data class Request(
        val id: JsonPrimitive,
        val method: String,
        val params: JsonObject,
    ) : ServerEvent
}

class RpcException(
    val code: Int,
    override val message: String,
    val data: JsonElement?,
) : Exception(message)

class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

class UnsupportedThreadHistoryModeException(
    val historyMode: ThreadHistoryMode,
) : Exception("不支持 ${historyMode.name.lowercase()} 历史格式")

class ConnectionException(
    message: String,
    cause: Throwable? = null,
    val rejected: Boolean = false,
) : IOException(message, cause)
