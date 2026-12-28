package com.tapmyagent.android.domain

import com.tapmyagent.android.data.local.ServerSettings
import com.tapmyagent.android.data.local.ServerStore
import com.tapmyagent.android.data.remote.AppServerClientFactory
import com.tapmyagent.android.data.remote.AppServerConnection
import com.tapmyagent.android.data.remote.ResolvedProxyConnection
import com.tapmyagent.android.data.remote.SshHostKeyVerificationException
import com.tapmyagent.android.data.remote.requiredString
import com.tapmyagent.android.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import java.util.UUID

internal class ServerProfiles(
    private val serverStore: ServerStore,
    private val serverSettings: StateFlow<ServerSettings>,
    private val clientFactory: AppServerClientFactory,
    private val applicationScope: CoroutineScope,
    private val connect: suspend (String) -> Unit,
    private val reconnectProxyServers: suspend (String) -> Unit,
) {
    fun validateEngine(engine: Engine, endpoint: String) {
        require(engine != Engine.AGY || endpoint.trim().startsWith("wss://", ignoreCase = true)) {
            "Antigravity 需要使用 wss:// 加密连接"
        }
    }

    suspend fun pairMac(name: String, endpoint: String, code: String) {
        val root = validateMacEndpoint(endpoint)
        val label = name.trim()
        require(label.isNotBlank()) { "请输入主机名称" }
        val names = listOf("$label · Codex", "$label · AGY 桌面")
        require(serverStore.settings.first().servers.none {
            it.name in names || it.webSocketUrl in listOf("$root/codex", "$root/agy")
        }) { "已添加此主机，请先移除旧配对入口" }
        val conn = clientFactory.create(
            endpoint = "$root/pair", token = validatePairingCode(code),
            proxy = null, parentContext = applicationScope.coroutineContext,
        )
        try {
            conn.connect()
            check(conn.isPairing) { "未连接到 Mac 配对服务" }
            val response = conn.request("mac/pair").jsonObject
            val role = response.requiredString("role")
            require(role == "operator" || role == "viewer")
            val profiles = buildList {
                if (role == "operator") add(ServerProfile(UUID.randomUUID().toString(), names[0],
                    "$root/codex", ServerAuthentication.CAPABILITY_TOKEN))
                add(ServerProfile(UUID.randomUUID().toString(), names[1],
                    "$root/agy", ServerAuthentication.CAPABILITY_TOKEN, engine = Engine.AGY))
            }
            val token = response.requiredString("token")
            require(token.matches(Regex("[a-f0-9]{64}")))
            serverStore.addPairedServers(profiles, token)
            serverSettings.first { it.activeServerId == profiles.last().id }
            applicationScope.launch { runSuspendCatching { connect(profiles.last().id) } }
        } finally {
            conn.abort()
        }
    }

    suspend fun addServer(
        name: String,
        endpoint: String,
        token: String,
        proxyId: String? = null,
        engine: Engine = Engine.CODEX,
    ): ServerProfile {
        validateEngine(engine, endpoint)
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "请输入服务器名称" }
        require(serverStore.settings.first().servers.none { it.name == normalizedName }) { "服务器名称已存在" }
        val normalizedEndpoint = validateWebSocketEndpoint(endpoint)
        val normalizedToken = validateCapabilityToken(token)
        require(proxyId == null || serverStore.settings.first().proxies.any { it.id == proxyId }) { "代理不存在" }

        val profile = ServerProfile(
            id = UUID.randomUUID().toString(),
            name = normalizedName,
            webSocketUrl = normalizedEndpoint,
            authentication = ServerAuthentication.CAPABILITY_TOKEN,
            engine = engine,
            proxyId = proxyId,
        )
        serverStore.addServer(profile, normalizedToken)
        serverSettings.first { settings -> settings.servers.any { it.id == profile.id } }
        applicationScope.launch {
            runSuspendCatching { connect(profile.id) }
        }
        return profile
    }

    suspend fun testServerConnection(
        endpoint: String,
        token: String,
        proxyId: String? = null,
        engine: Engine = Engine.CODEX,
    ): ProxyTestResult = testConnection(endpoint, token, resolveProxy(proxyId), engine)

    private suspend fun testConnection(
        endpoint: String,
        token: String,
        proxy: ResolvedProxyConnection?,
        engine: Engine,
    ): ProxyTestResult {
        validateEngine(engine, endpoint)
        val connection = clientFactory.create(
            endpoint = validateWebSocketEndpoint(endpoint),
            token = validateCapabilityToken(token),
            proxy = proxy,
            parentContext = applicationScope.coroutineContext,
        )
        return try {
            connection.connect()
            connection.verifyEngine(engine)
            connection.close()
            ProxyTestResult.Succeeded
        } catch (error: CancellationException) {
            connection.abort()
            throw error
        } catch (error: Throwable) {
            connection.abort()
            error.hostKeyConfirmation() ?: throw error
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
        val server = settings.servers.singleOrNull { it.id == serverId } ?: error("服务器不存在")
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
                server.webSocketUrl,
                serverStore.readToken(serverId),
                ResolvedProxyConnection(prepared.profile, credential),
                server.engine,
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
            token = serverStore.readToken(serverId),
            proxy = resolveProxy(server.proxyId),
            parentContext = applicationScope.coroutineContext,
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
