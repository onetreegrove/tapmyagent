package com.tapmyagent.android.domain

import com.tapmyagent.android.data.local.ServerSettings
import com.tapmyagent.android.data.local.ServerStore
import com.tapmyagent.android.data.remote.AppServerClientFactory
import com.tapmyagent.android.data.remote.AppServerConnection
import com.tapmyagent.android.data.remote.ResolvedProxyConnection
import com.tapmyagent.android.data.remote.ServerEvent
import com.tapmyagent.android.data.remote.SshHostKeyVerificationException
import com.tapmyagent.android.data.remote.requiredString
import com.tapmyagent.android.util.runSuspendCatching
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal class ConfirmGatewayCertificate(val fingerprint: String) : Exception("请核对 Mac 网关证书")

internal class ServerProfiles(
    private val serverStore: ServerStore,
    private val serverSettings: StateFlow<ServerSettings>,
    private val clientFactory: AppServerClientFactory,
    private val applicationScope: CoroutineScope,
    private val reconnectProxyServers: suspend (String) -> Unit,
) {
    private val pairing = Mutex()

    private suspend fun pairingProxy(root: String, proxyId: String?, pin: String?): ResolvedProxyConnection? {
        val proxy = resolveProxy(proxyId)
        if (pin == null) clientFactory.inspect(root, proxy)?.let { throw ConfirmGatewayCertificate(it) }
        return proxy
    }

    suspend fun pair(name: String, endpoint: String, code: String, proxyId: String?, pin: String? = null) = pairing.withLock {
        val root = validateGatewayRoot(endpoint)
        val label = name.trim()
        require(label.isNotBlank()) { "请输入服务器名称" }
        require(serverStore.settings.first().gateways.none { it.name == label || it.root == root }) { "服务器名称或地址已存在" }
        val conn = clientFactory.create("$root/pair", validatePairingCode(code), pairingProxy(root, proxyId, pin), applicationScope.coroutineContext, pin)
        try {
            conn.connect()
            conn.verifyGateway("pair")
            val response = conn.request("device/pair").jsonObject
            val token = response.requiredString("token")
            require(token.matches(Regex("[a-f0-9]{64}")))
            val host = GatewayProfile(UUID.randomUUID().toString(), label, root, response.requiredString("id"), proxyId, certificateSha256 = pin)
            // Persist before discovery. A temporary catalog outage must not burn a second pairing code.
            serverStore.addGateway(host, token)
            serverSettings.first { settings -> settings.gateways.any { it.id == host.id } }
            runSuspendCatching { discover(host, activate = true) }
            Unit
        } finally {
            conn.abort()
        }
    }

    suspend fun discover(host: GatewayProfile, subscribe: Boolean = false, activate: Boolean = false, onReady: () -> Unit = {}) {
        val connection = clientFactory.create("${host.root}/gateway", serverStore.readToken(host.id),
            resolveProxy(host.proxyId), applicationScope.coroutineContext, host.certificateSha256)
        try {
            connection.connect()
            connection.verifyGateway("gateway")
            val reply = connection.request("engines/list", buildJsonObject { put("subscribe", subscribe) }).jsonObject
            serverStore.replaceEngines(host, reply.engineList(), activate)
            onReady()
            if (subscribe) connection.events.collect { event ->
                if (event is ServerEvent.Notification && event.method == "engines/changed") {
                    serverStore.replaceEngines(host, event.params.engineList())
                }
            }
        } finally {
            connection.abort()
        }
    }

    suspend fun testPairing(endpoint: String, code: String, proxyId: String?, pin: String? = null): ProxyTestResult {
        val root = validateGatewayRoot(endpoint)
        val key = validatePairingCode(code)
        val proxy = try {
            pairingProxy(root, proxyId, pin)
        } catch (error: java.io.IOException) {
            return error.hostKeyConfirmation() ?: throw error
        }
        return probe("$root/pair", key, proxy, "pair", pin)
    }

    suspend fun testGateway(id: String, proxyId: String?): ProxyTestResult {
        val host = serverStore.settings.first().gateways.single { it.id == id }
        return testConnection(host, resolveProxy(proxyId))
    }

    private suspend fun testConnection(host: GatewayProfile, proxy: ResolvedProxyConnection?) =
        probe("${host.root}/gateway", serverStore.readToken(host.id), proxy, "gateway", host.certificateSha256)

    private suspend fun probe(url: String, key: String, proxy: ResolvedProxyConnection?, channel: String, pin: String?): ProxyTestResult {
        val connection = clientFactory.create(url, key, proxy, applicationScope.coroutineContext, pin)
        return try {
            connection.connect()
            connection.verifyGateway(channel)
            if (channel == "gateway") connection.request("engines/list").jsonObject.engineList()
            ProxyTestResult.Succeeded
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            error.hostKeyConfirmation() ?: throw error
        } finally {
            connection.abort()
        }
    }

    internal suspend fun saveProxy(proxyId: String?, name: String, draft: ProxyDraft): ProxyProfile {
        val settings = serverStore.settings.first()
        val current = proxyId?.let { id -> settings.proxies.singleOrNull { it.id == id } ?: error("代理不存在") }
        val normalizedName = validateProxyName(name)
        require(settings.proxies.none {
            it.id != proxyId && it.name.equals(normalizedName, ignoreCase = true)
        }) { "代理名称已存在" }
        val prepared = draft.prepare(current)
        val profile = prepared.profile.copy(
            name = normalizedName,
            id = proxyId ?: UUID.randomUUID().toString(),
            version = (current?.version ?: 0L) + 1,
        )
        if (proxyId == null) {
            serverStore.addProxy(profile, prepared.credential)
        } else {
            serverStore.updateProxy(profile, prepared.credential, clearCredential = !prepared.reuseCredential)
            reconnectProxyServers(proxyId)
        }
        return serverSettings.first { stored ->
            stored.proxies.any { it.id == profile.id && it.version == profile.version }
        }.proxies.single { it.id == profile.id }
    }

    suspend fun removeProxy(proxyId: String) {
        serverStore.removeProxy(proxyId)
    }

    internal suspend fun testProxy(proxyId: String?, serverId: String, draft: ProxyDraft): ProxyTestResult {
        val settings = serverStore.settings.first()
        val server = settings.gateways.singleOrNull { it.id == serverId } ?: error("服务器不存在")
        val current = proxyId?.let { id -> settings.proxies.singleOrNull { it.id == id } ?: error("代理不存在") }
        val prepared = draft.prepare(current)
        val credential = if (prepared.reuseCredential) {
            serverStore.readProxyCredential(requireNotNull(proxyId))
        } else prepared.credential
        val unchanged = current != null && current.configuration == prepared.profile.configuration &&
            current.sshHostKey == prepared.profile.sshHostKey && prepared.credential == null &&
            current.credentialConfigured == prepared.reuseCredential
        val result = runSuspendCatching {
            testConnection(
                server,
                ResolvedProxyConnection(prepared.profile, credential),
            )
        }
        if (unchanged && result.getOrNull() !is ProxyTestResult.HostKeyConfirmationRequired) {
            serverStore.recordProxyTest(requireNotNull(proxyId), result.isSuccess)
        }
        return result.getOrThrow()
    }

    suspend fun confirmSshHostKey(proxyId: String, observed: SshHostKeyRecord) {
        val proxy = serverStore.settings.first().proxies.singleOrNull { it.id == proxyId } ?: error("代理不存在")
        val configuration = proxy.configuration as? ProxyConfiguration.Ssh ?: error("当前代理不是 SSH 代理")
        require(observed.host == configuration.host && observed.port == configuration.port) { "SSH 主机密钥与代理地址不匹配" }
        serverStore.confirmSshHostKey(
            proxyId,
            observed.copy(confirmedAtMillis = System.currentTimeMillis()),
        )
        reconnectProxyServers(proxyId)
    }

    suspend fun open(server: ServerProfile): AppServerConnection {
        val serverId = server.id
        val connection = clientFactory.create(
            endpoint = server.webSocketUrl,
            token = serverStore.readToken(server.gateway.id),
            proxy = resolveProxy(server.proxyId),
            parentContext = applicationScope.coroutineContext,
            pin = server.gateway.certificateSha256,
        )
        connection.diagnostics.serverId = serverId
        try {
            connection.connect()
            connection.verifyEngine(server.engine)
            check(connection.status.value is ConnectionStatus.Connected) { "服务器连接已中断" }
            return connection
        } catch (error: CancellationException) {
            connection.abort()
            throw error
        } catch (error: Throwable) {
            connection.diagnostics.warning("connection_setup_failed", error)
            connection.abort()
            throw error
        }
    }

    private suspend fun resolveProxy(proxyId: String?): ResolvedProxyConnection? {
        if (proxyId == null) return null
        val profile = serverStore.settings.first().proxies.singleOrNull { it.id == proxyId }
            ?: error("服务器引用的代理不存在")
        return ResolvedProxyConnection(profile, serverStore.readProxyCredential(proxyId))
    }
}

internal fun Throwable.hostKeyConfirmation(): ProxyTestResult.HostKeyConfirmationRequired? =
    when (val key = findSshHostKeyError()) {
        is SshHostKeyVerificationException.Unknown ->
            ProxyTestResult.HostKeyConfirmationRequired(key.observed, null)
        is SshHostKeyVerificationException.Changed ->
            ProxyTestResult.HostKeyConfirmationRequired(key.observed, key.previous)
        null -> null
    }

private fun Throwable.findSshHostKeyError(): SshHostKeyVerificationException? {
    var current: Throwable? = this
    while (current != null) {
        if (current is SshHostKeyVerificationException) return current
        current = current.cause
    }
    return null
}
