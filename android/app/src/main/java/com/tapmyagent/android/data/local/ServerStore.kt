package com.tapmyagent.android.data.local

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.tapmyagent.android.domain.HttpProxyAuthentication
import com.tapmyagent.android.domain.ProxyConfiguration
import com.tapmyagent.android.domain.ProxyLastTest
import com.tapmyagent.android.domain.ProxyProfile
import com.tapmyagent.android.domain.ProxyTlsPolicy
import com.tapmyagent.android.domain.GatewayProfile
import com.tapmyagent.android.domain.Engine
import com.tapmyagent.android.domain.ServerProfile
import com.tapmyagent.android.domain.Socks5Authentication
import com.tapmyagent.android.domain.Socks5DnsResolution
import com.tapmyagent.android.domain.SshAuthentication
import com.tapmyagent.android.domain.SshHostKeyRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.serverDataStore by preferencesDataStore(name = "servers")

data class ServerSettings(
    val gateways: List<GatewayProfile>,
    val proxies: List<ProxyProfile>,
    val activeServerId: String?,
) {
    val servers: List<ServerProfile> = gateways.flatMap { it.targets }
}

internal fun selectTarget(gateways: List<GatewayProfile>, current: String?): String? {
    val available = gateways.flatMap { it.targets }.filter { it.engine.available }
    return available.firstOrNull { it.id == current }?.id
        ?: available.firstOrNull { it.gateway.id == current?.substringBefore('.') }?.id
        ?: available.firstOrNull { it.engine.status == "online" }?.id
        ?: available.firstOrNull()?.id
}

class ServerStore(
    private val context: Context,
    private val credentialCipher: CredentialCipher,
    private val json: Json,
) {
    internal val cache = ReadingCache(context, credentialCipher)
    internal val tasks = TaskPreferences(context)
    internal val permissions = PermissionStore(context.serverDataStore)
    val settings: Flow<ServerSettings> = context.serverDataStore.data.map { preferences ->
        preferences[SETTINGS_KEY]
            ?.let { json.decodeStoredSettings(it) }
            ?.toDomain()
            ?: ServerSettings(gateways = emptyList(), proxies = emptyList(), activeServerId = null)
    }

    suspend fun addGateway(profile: GatewayProfile, token: String) {
        val encrypted = encrypt(token)
        update { current ->
            require(current.gateways.none { it.profile.root == profile.root || it.profile.name == profile.name }) {
                "服务器名称或地址已存在"
            }
            require(profile.proxyId == null || current.proxies.any { it.id == profile.proxyId }) { "代理不存在" }
            current.copy(gateways = current.gateways + StoredGateway(profile, encrypted))
        }
    }

    suspend fun updateGateway(id: String, name: String, proxyId: String?) {
        update { current ->
            require(current.gateways.any { it.profile.id == id }) { "服务器不存在" }
            require(current.gateways.none { it.profile.id != id && it.profile.name == name }) { "服务器名称已存在" }
            require(proxyId == null || current.proxies.any { it.id == proxyId }) { "代理不存在" }
            current.copy(gateways = current.gateways.map {
                if (it.profile.id == id) it.copy(profile = it.profile.copy(name = name, proxyId = proxyId)) else it
            })
        }
    }

    suspend fun replaceEngines(profile: GatewayProfile, engines: List<Engine>, activate: Boolean = false) {
        update { current ->
            val stored = current.gateways.singleOrNull { it.profile.id == profile.id } ?: return@update current
            if (stored.profile.proxyId != profile.proxyId) return@update current
            val next = stored.profile.copy(engines = engines)
            val gateways = current.gateways.map {
                if (it == stored) it.copy(profile = next, knownIds = it.knownIds + engines.map(Engine::id)) else it
            }
            val preferred = if (activate) selectTarget(listOf(next), null) else null
            current.copy(gateways = gateways, activeServerId = preferred ?: selectTarget(gateways.map { it.profile }, current.activeServerId))
        }
    }

    suspend fun removeGateway(id: String): Set<String> {
        var removed = emptySet<String>()
        update { current ->
            val old = current.gateways.single { it.profile.id == id }
            removed = old.scopes()
            val remaining = current.gateways - old
            current.copy(gateways = remaining, activeServerId = selectTarget(remaining.map { it.profile }, current.activeServerId))
        }
        return removed
    }

    suspend fun selectServer(serverId: String) {
        update { current ->
            require(current.gateways.any { it.profile.targets.any { s -> s.id == serverId && s.engine.available } }) { "引擎不可用" }
            current.copy(activeServerId = serverId)
        }
    }

    suspend fun readToken(gatewayId: String): String {
        val gateway = readStored().gateways.singleOrNull { it.profile.id == gatewayId } ?: error("服务器不存在")
        return decrypt(gateway.token)
    }

    suspend fun addProxy(profile: ProxyProfile, credential: String?) {
        val encryptedCredential = credential?.let { encrypt(it) }
        requireCredential(profile.configuration, encryptedCredential)
        update { current ->
            require(current.proxies.none { it.id == profile.id }) { "代理 ID 已存在" }
            require(current.proxies.none { it.name.equals(profile.name, ignoreCase = true) }) { "代理名称已存在" }
            current.copy(proxies = current.proxies + profile.toStored(encryptedCredential))
        }
    }

    suspend fun updateProxy(profile: ProxyProfile, credential: String?, clearCredential: Boolean) {
        val encryptedCredential = credential?.let { encrypt(it) }
        update { current ->
            val previous = current.proxies.singleOrNull { it.id == profile.id } ?: error("代理不存在")
            require(current.proxies.none {
                it.id != profile.id && it.name.equals(profile.name, ignoreCase = true)
            }) { "代理名称已存在" }
            val reusable = previous.configuration.credentialKind() == profile.configuration.credentialKind()
            val resolvedCredential = when {
                profile.configuration.credentialKind() == CredentialKind.NONE -> null
                encryptedCredential != null -> encryptedCredential
                clearCredential -> null
                reusable -> previous.credential
                else -> null
            }
            requireCredential(profile.configuration, resolvedCredential)
            current.copy(
                proxies = current.proxies.map { stored ->
                    if (stored.id == profile.id) profile.toStored(resolvedCredential, stored.createdAtMillis)
                    else stored
                },
            )
        }
    }

    suspend fun removeProxy(proxyId: String) {
        update { current ->
            require(current.proxies.any { it.id == proxyId }) { "代理不存在" }
            require(current.gateways.none { it.profile.proxyId == proxyId }) { "代理仍被服务器引用" }
            current.copy(proxies = current.proxies.filterNot { it.id == proxyId })
        }
    }

    suspend fun readProxyCredential(proxyId: String): String? {
        val proxy = readStored().proxies.singleOrNull { it.id == proxyId } ?: error("代理不存在")
        return proxy.credential?.let { decrypt(it) }
    }

    suspend fun confirmSshHostKey(proxyId: String, record: SshHostKeyRecord) {
        updateProxyMetadata(proxyId) { proxy ->
            val target = proxy.configuration as? StoredProxyConfiguration.Ssh ?: error("当前代理不是 SSH 代理")
            require(record.host == target.host && record.port == target.port) { "SSH 地址已变化，请重新测试" }
            proxy.copy(
                version = proxy.version + 1,
                sshHostKey = record.toStored(),
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    suspend fun removeSshHostKey(proxyId: String) {
        updateProxyMetadata(proxyId) { proxy ->
            proxy.copy(
                version = proxy.version + 1,
                sshHostKey = null,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    suspend fun recordProxyTest(proxyId: String, succeeded: Boolean) {
        updateProxyMetadata(proxyId) { proxy ->
            proxy.copy(
                lastTest = StoredProxyLastTest(succeeded, System.currentTimeMillis()),
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun updateProxyMetadata(
        proxyId: String,
        transform: (StoredProxy) -> StoredProxy,
    ) {
        update { current ->
            require(current.proxies.any { it.id == proxyId }) { "代理不存在" }
            current.copy(
                proxies = current.proxies.map { proxy ->
                    if (proxy.id == proxyId) transform(proxy) else proxy
                },
            )
        }
    }

    private suspend fun readStored(): StoredSettings = context.serverDataStore.data
        .map { preferences ->
            preferences[SETTINGS_KEY]?.let { value -> json.decodeStoredSettings(value) } ?: StoredSettings()
        }
        .first()

    private suspend fun encrypt(value: String): EncryptedCredential =
        withContext(Dispatchers.IO) { credentialCipher.encrypt(value) }

    private suspend fun decrypt(value: EncryptedCredential): String =
        withContext(Dispatchers.IO) { credentialCipher.decrypt(value) }

    private suspend fun update(transform: (StoredSettings) -> StoredSettings) {
        context.serverDataStore.edit { preferences ->
            val current = preferences[SETTINGS_KEY]
                ?.let { json.decodeStoredSettings(it) }
                ?: StoredSettings()
            val next = transform(current)
            if (next == current) return@edit
            current.gateways.filter { old -> next.gateways.none { it.profile.id == old.profile.id } }
                .flatMap { it.scopes() }.forEach { permissions.clearServer(preferences, it) }
            preferences[SETTINGS_KEY] = json.encodeToString(StoredSettings.serializer(), next)
        }
    }

    private fun Json.decodeStoredSettings(value: String): StoredSettings =
        decodeFromString(StoredSettings.serializer(), value)

    private companion object {
        val SETTINGS_KEY = stringPreferencesKey("gateway_settings_v1")
    }
}

@Serializable
private data class StoredSettings(
    val gateways: List<StoredGateway> = emptyList(),
    val proxies: List<StoredProxy> = emptyList(),
    val activeServerId: String? = null,
) {
    fun toDomain(): ServerSettings {
        val referenceCounts = gateways.mapNotNull { it.profile.proxyId }.groupingBy { it }.eachCount()
        return ServerSettings(
            gateways = gateways.map { it.profile },
            proxies = proxies.map { it.toDomain(referenceCounts[it.id] ?: 0) },
            // Wait for live discovery before connecting to an incompatible cached engine.
            activeServerId = activeServerId?.takeIf { id ->
                gateways.any { stored -> stored.profile.targets.any { it.id == id && it.engine.available } }
            },
        )
    }
}

@Serializable
private data class StoredGateway(
    val profile: GatewayProfile,
    val token: EncryptedCredential,
    val knownIds: Set<String> = emptySet(),
) {
    fun scopes() = knownIds.map(profile::scope).toSet()
}

@Serializable
private data class StoredProxy(
    val id: String,
    val name: String,
    val version: Long,
    val configuration: StoredProxyConfiguration,
    val credential: EncryptedCredential? = null,
    val sshHostKey: StoredSshHostKey? = null,
    val lastTest: StoredProxyLastTest? = null,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
) {
    fun toDomain(referenceCount: Int): ProxyProfile = ProxyProfile(
        id = id,
        name = name,
        version = version,
        configuration = configuration.toDomain(),
        credentialConfigured = credential != null,
        sshHostKey = sshHostKey?.toDomain(),
        lastTest = lastTest?.toDomain(),
        referencedServerCount = referenceCount,
    )
}

@Serializable
private sealed interface StoredProxyConfiguration {
    @Serializable
    @SerialName("httpConnect")
    data class HttpConnect(
        val url: String,
        val authentication: String,
        val username: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val connectTimeoutMillis: Long,
        val tlsPolicy: String,
    ) : StoredProxyConfiguration

    @Serializable
    @SerialName("socks5")
    data class Socks5(
        val host: String,
        val port: Int,
        val authentication: String,
        val username: String? = null,
        val dnsResolution: String,
        val connectTimeoutMillis: Long,
    ) : StoredProxyConfiguration

    @Serializable
    @SerialName("ssh")
    data class Ssh(
        val host: String,
        val port: Int,
        val username: String,
        val authentication: String,
        val privateKeyUri: String? = null,
        val connectTimeoutMillis: Long,
        val keepAliveIntervalMillis: Int,
        val keepAliveMaxFailures: Int,
    ) : StoredProxyConfiguration
}

@Serializable
private data class StoredSshHostKey(
    val host: String,
    val port: Int,
    val algorithm: String,
    val sha256Fingerprint: String,
    val confirmedAtMillis: Long,
) {
    fun toDomain() = SshHostKeyRecord(host, port, algorithm, sha256Fingerprint, confirmedAtMillis)
}

@Serializable
private data class StoredProxyLastTest(
    val succeeded: Boolean,
    val testedAtMillis: Long,
) {
    fun toDomain() = ProxyLastTest(succeeded, testedAtMillis)
}

private enum class CredentialKind {
    NONE,
    HTTP_BASIC,
    HTTP_BEARER,
    SOCKS_PASSWORD,
    SSH_PASSPHRASE,
    SSH_PASSWORD,
}

private fun StoredProxyConfiguration.credentialKind(): CredentialKind = toDomain().credentialKind()

private fun ProxyConfiguration.credentialKind(): CredentialKind = when (this) {
    is ProxyConfiguration.HttpConnect -> when (authentication) {
        HttpProxyAuthentication.NONE -> CredentialKind.NONE
        HttpProxyAuthentication.BASIC -> CredentialKind.HTTP_BASIC
        HttpProxyAuthentication.BEARER -> CredentialKind.HTTP_BEARER
    }
    is ProxyConfiguration.Socks5 -> when (authentication) {
        Socks5Authentication.NONE -> CredentialKind.NONE
        Socks5Authentication.USERNAME_PASSWORD -> CredentialKind.SOCKS_PASSWORD
    }
    is ProxyConfiguration.Ssh -> when (authentication) {
        SshAuthentication.PRIVATE_KEY -> CredentialKind.SSH_PASSPHRASE
        SshAuthentication.PASSWORD -> CredentialKind.SSH_PASSWORD
    }
}

private fun requireCredential(configuration: ProxyConfiguration, credential: EncryptedCredential?) {
    val required = when (configuration.credentialKind()) {
        CredentialKind.HTTP_BASIC,
        CredentialKind.HTTP_BEARER,
        CredentialKind.SOCKS_PASSWORD,
        CredentialKind.SSH_PASSWORD,
        -> true
        CredentialKind.NONE,
        CredentialKind.SSH_PASSPHRASE,
        -> false
    }
    require(!required || credential != null) { "当前认证方式需要凭据" }
}

private fun ProxyProfile.toStored(
    credential: EncryptedCredential?,
    createdAtMillis: Long = System.currentTimeMillis(),
): StoredProxy {
    val now = System.currentTimeMillis()
    return StoredProxy(
        id = id,
        name = name,
        version = version,
        configuration = configuration.toStored(),
        credential = credential,
        sshHostKey = sshHostKey?.toStored(),
        lastTest = lastTest?.let { StoredProxyLastTest(it.succeeded, it.testedAtMillis) },
        createdAtMillis = createdAtMillis,
        updatedAtMillis = now,
    )
}

private fun ProxyConfiguration.toStored(): StoredProxyConfiguration = when (this) {
    is ProxyConfiguration.HttpConnect -> StoredProxyConfiguration.HttpConnect(
        url = url,
        authentication = authentication.name,
        username = username,
        headers = headers,
        connectTimeoutMillis = connectTimeoutMillis,
        tlsPolicy = tlsPolicy.name,
    )
    is ProxyConfiguration.Socks5 -> StoredProxyConfiguration.Socks5(
        host = host,
        port = port,
        authentication = authentication.name,
        username = username,
        dnsResolution = dnsResolution.name,
        connectTimeoutMillis = connectTimeoutMillis,
    )
    is ProxyConfiguration.Ssh -> StoredProxyConfiguration.Ssh(
        host = host,
        port = port,
        username = username,
        authentication = authentication.name,
        privateKeyUri = privateKeyUri,
        connectTimeoutMillis = connectTimeoutMillis,
        keepAliveIntervalMillis = keepAliveIntervalMillis,
        keepAliveMaxFailures = keepAliveMaxFailures,
    )
}

private fun StoredProxyConfiguration.toDomain(): ProxyConfiguration = when (this) {
    is StoredProxyConfiguration.HttpConnect -> ProxyConfiguration.HttpConnect(
        url = url,
        authentication = HttpProxyAuthentication.valueOf(authentication),
        username = username,
        headers = headers,
        connectTimeoutMillis = connectTimeoutMillis,
        tlsPolicy = ProxyTlsPolicy.valueOf(tlsPolicy),
    )
    is StoredProxyConfiguration.Socks5 -> ProxyConfiguration.Socks5(
        host = host,
        port = port,
        authentication = Socks5Authentication.valueOf(authentication),
        username = username,
        dnsResolution = Socks5DnsResolution.valueOf(dnsResolution),
        connectTimeoutMillis = connectTimeoutMillis,
    )
    is StoredProxyConfiguration.Ssh -> ProxyConfiguration.Ssh(
        host = host,
        port = port,
        username = username,
        authentication = SshAuthentication.valueOf(authentication),
        privateKeyUri = privateKeyUri,
        connectTimeoutMillis = connectTimeoutMillis,
        keepAliveIntervalMillis = keepAliveIntervalMillis,
        keepAliveMaxFailures = keepAliveMaxFailures,
    )
}

private fun SshHostKeyRecord.toStored() = StoredSshHostKey(
    host = host,
    port = port,
    algorithm = algorithm,
    sha256Fingerprint = sha256Fingerprint,
    confirmedAtMillis = confirmedAtMillis,
)
