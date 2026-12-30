package com.tapmyagent.android.data.remote

import android.content.ContentResolver
import android.util.Log
import androidx.core.net.toUri
import com.tapmyagent.android.domain.ProxyConfiguration
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import kotlin.coroutines.CoroutineContext

class AppServerClientFactory(
    private val json: Json,
    private val contentResolver: ContentResolver,
) {
    private val tunnelFactory = ProxyTunnelFactory(::readPrivateKey)

    internal suspend fun inspect(root: String, proxy: ResolvedProxyConnection?): String? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val target = WebSocketTarget.parse(root)
            // No pairing credential is sent until TLS has been checked outside the
            // WebSocket library. Some providers only report an empty close event.
            val raw = gatewaySocket(target, proxy, tunnelFactory)
            try {
                raw.use {
                    it.soTimeout = 8000
                    wrapTargetTls(it, target).close()
                }
                return@withContext null
            } catch (error: java.io.IOException) {
                if (error is java.net.SocketTimeoutException) throw error
            }
            val trust = GatewayTrust(null)
            gatewaySocket(target, proxy, tunnelFactory).use { socket ->
                try {
                    gatewayTls(socket, target, trust).close()
                } catch (error: java.io.IOException) {
                    trust.observed?.let { return@withContext it }
                    val cause = generateSequence<Throwable>(error) { it.cause }.last()
                    val hint = when (cause) {
                        is java.security.cert.CertificateExpiredException,
                        is java.security.cert.CertificateNotYetValidException -> "证书不在有效期内，请核对手机和 Mac 时间"
                        is java.security.cert.CertificateException -> "请检查网关证书和签发链"
                        else -> "未能取得网关证书，请检查手机到 Mac 的网络和端口"
                    }
                    throw javax.net.ssl.SSLHandshakeException(
                        "$hint（TLS · ${target.host}:${target.port} · ${cause.javaClass.simpleName}）",
                    ).apply { initCause(error) }
                }
                throw javax.net.ssl.SSLHandshakeException("证书探测未按预期终止，已取消连接")
            }
        }

    internal fun create(
        endpoint: String,
        token: String,
        proxy: ResolvedProxyConnection?,
        parentContext: CoroutineContext,
        pin: String? = null,
    ): AppServerConnection {
        val target = WebSocketTarget.parse(endpoint)
        return AppServerConnection(
            webSocketFactory = JavaWebSocketAppServerWebSocketFactory(
                endpoint = endpoint,
                token = token,
                socketFactory = if (proxy != null || pin != null) {
                    ProxyTunnelSocketFactory(target, proxy, tunnelFactory, pin)
                } else null,
            ),
            json = json,
            connectTimeoutMillis = proxy?.profile?.configuration?.proxyConnectTimeoutMillis()
                ?.let { proxyTimeout -> proxyTimeout * 2 + INITIALIZATION_TIMEOUT_MILLIS }
                ?: INITIALIZATION_TIMEOUT_MILLIS,
            parentContext = parentContext,
            logWarning = { message -> Log.w("TapMyAgentConnection", message) },
        )
    }

    private fun readPrivateKey(uri: String): ByteArray {
        val input = contentResolver.openInputStream(uri.toUri()) ?: error("无法打开 SSH 私钥")
        return input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_PRIVATE_KEY_BYTES) { "SSH 私钥不能超过 1 MiB" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private companion object {
        const val MAX_PRIVATE_KEY_BYTES = 1024 * 1024
        const val INITIALIZATION_TIMEOUT_MILLIS = 12_000L
    }
}

private fun ProxyConfiguration.proxyConnectTimeoutMillis(): Long = when (this) {
    is ProxyConfiguration.HttpConnect -> connectTimeoutMillis
    is ProxyConfiguration.Socks5 -> connectTimeoutMillis
    is ProxyConfiguration.Ssh -> connectTimeoutMillis
}
