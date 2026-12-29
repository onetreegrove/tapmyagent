package com.tapmyagent.android.data.remote

import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

internal fun X509Certificate.fingerprint(): String =
    MessageDigest.getInstance("SHA-256").digest(encoded).joinToString(":") { "%02X".format(it) }

// Android network XML cannot express a per-gateway, runtime-confirmed identity.
// The discovery manager always throws. The other accepts only the exact valid
// self-signed server leaf. gatewayTls checks the hostname before returning a socket.
@android.annotation.SuppressLint("CustomX509TrustManager")
internal class GatewayTrust(private val pin: String?) : X509TrustManager {
    var observed: String? = null
        private set

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("不接受客户端证书")

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("缺少服务器证书")
        val actual = leaf.fingerprint()
        if (pin != null && pin != actual) throw CertificateException("服务器证书已更换，已拒绝连接，请在 Mac 上核实")
        leaf.checkValidity()
        if (leaf.issuerX500Principal != leaf.subjectX500Principal) throw CertificateException("请检查服务器证书链")
        val usages = leaf.extendedKeyUsage
        if (usages != null && "1.3.6.1.5.5.7.3.1" !in usages && "2.5.29.37.0" !in usages) {
            throw CertificateException("证书未授权用于 TLS 服务")
        }
        leaf.verify(leaf.publicKey)
        if (pin == null) {
            observed = actual
            throw CertificateException("待核对的自签名证书")
        }
    }
}

// A null pin always aborts TLS. No WebSocket request is made by the discovery probe.
internal fun gatewayTls(raw: Socket, target: WebSocketTarget, trust: GatewayTrust): SSLSocket {
    require(target.secure)
    val factory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    val ssl = factory.createSocket(raw, target.host, target.port, true) as SSLSocket
    ssl.soTimeout = 8000
    ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
    ssl.startHandshake()
    if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(target.host, ssl.session)) {
        ssl.close()
        throw SSLHandshakeException("证书与网关地址不匹配")
    }
    ssl.soTimeout = 0
    return ssl
}

internal fun gatewaySocket(target: WebSocketTarget, proxy: ResolvedProxyConnection?, tunnels: ProxyTunnelFactory): Socket {
    if (proxy != null) return tunnels.open(target, proxy)
    val raw = Socket()
    try {
        raw.connect(InetSocketAddress(target.host, target.port), 8000)
        return raw
    } catch (error: Throwable) {
        raw.close()
        throw error
    }
}
