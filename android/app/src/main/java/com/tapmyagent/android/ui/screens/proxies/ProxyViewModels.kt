package com.tapmyagent.android.ui.screens.proxies

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.DEFAULT_PROXY_CONNECT_TIMEOUT_MILLIS
import com.tapmyagent.android.domain.DEFAULT_SSH_KEEP_ALIVE_INTERVAL_MILLIS
import com.tapmyagent.android.domain.DEFAULT_SSH_KEEP_ALIVE_MAX_FAILURES
import com.tapmyagent.android.domain.HttpProxyAuthentication
import com.tapmyagent.android.domain.ProxyConfiguration
import com.tapmyagent.android.domain.ProxyDraft
import com.tapmyagent.android.domain.ProxyProfile
import com.tapmyagent.android.domain.ProxyTestResult
import com.tapmyagent.android.domain.ProxyTlsPolicy
import com.tapmyagent.android.domain.GatewayProfile
import com.tapmyagent.android.domain.Socks5Authentication
import com.tapmyagent.android.domain.Socks5DnsResolution
import com.tapmyagent.android.domain.SshAuthentication
import com.tapmyagent.android.domain.SshHostKeyRecord
import com.tapmyagent.android.domain.UserFacingError
import com.tapmyagent.android.domain.parseProxyHeaders
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ProxyListUiState(
    val proxies: List<ProxyProfile> = emptyList(),
    val removingProxyId: String? = null,
    val errorMessage: UserFacingError? = null,
)

class ProxyListViewModel(
    private val repository: AgentRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ProxyListUiState())
    val state: StateFlow<ProxyListUiState> = mutableState

    init {
        viewModelScope.launch {
            repository.proxies.collect { proxies -> mutableState.update { it.copy(proxies = proxies) } }
        }
    }

    fun remove(proxyId: String) {
        val proxy = mutableState.value.proxies.singleOrNull { it.id == proxyId } ?: return
        if (proxy.referencedServerCount != 0 || mutableState.value.removingProxyId != null) return
        viewModelScope.launch {
            mutableState.update { it.copy(removingProxyId = proxyId, errorMessage = null) }
            runSuspendCatching { repository.removeProxy(proxyId) }
                .onFailure { error ->
                    mutableState.update { it.copy(errorMessage = error.toUserFacingError("删除代理失败")) }
                }
            mutableState.update { it.copy(removingProxyId = null) }
        }
    }

    fun clearError() {
        mutableState.update { it.copy(errorMessage = null) }
    }

    companion object {
        fun factory(repository: AgentRepository): ViewModelProvider.Factory = viewModelFactory {
            initializer { ProxyListViewModel(repository) }
        }
    }
}

enum class ProxyType {
    HTTP_CONNECT,
    SOCKS5,
    SSH,
}

data class ProxyEditorUiState(
    val isEditing: Boolean,
    val isLoading: Boolean = isEditing,
    val name: String = "",
    val type: ProxyType = ProxyType.HTTP_CONNECT,
    val httpUrl: String = "",
    val httpAuthentication: HttpProxyAuthentication = HttpProxyAuthentication.NONE,
    val httpUsername: String = "",
    val httpHeaders: String = "",
    val httpTlsPolicy: ProxyTlsPolicy = ProxyTlsPolicy.STRICT,
    val host: String = "",
    val port: String = "",
    val socksAuthentication: Socks5Authentication = Socks5Authentication.NONE,
    val socksUsername: String = "",
    val socksDnsResolution: Socks5DnsResolution = Socks5DnsResolution.PROXY,
    val sshUsername: String = "",
    val sshAuthentication: SshAuthentication = SshAuthentication.PRIVATE_KEY,
    val privateKeyUri: String? = null,
    val credential: String = "",
    val credentialConfigured: Boolean = false,
    val clearCredential: Boolean = false,
    val timeoutSeconds: String = (DEFAULT_PROXY_CONNECT_TIMEOUT_MILLIS / 1_000).toString(),
    val keepAliveSeconds: String = (DEFAULT_SSH_KEEP_ALIVE_INTERVAL_MILLIS / 1_000).toString(),
    val keepAliveMaxFailures: String = DEFAULT_SSH_KEEP_ALIVE_MAX_FAILURES.toString(),
    val sshHostKey: SshHostKeyRecord? = null,
    val servers: List<GatewayProfile> = emptyList(),
    val testServerId: String? = null,
    val pendingHostKey: ProxyTestResult.HostKeyConfirmationRequired? = null,
    val isSaving: Boolean = false,
    val isTesting: Boolean = false,
    val errorMessage: UserFacingError? = null,
) {
    val isBusy: Boolean
        get() = isSaving || isTesting

    val canSave: Boolean
        get() = !isLoading && !isBusy && name.isNotBlank()

    val canTest: Boolean
        get() = !isLoading && !isBusy && testServerId != null
}

class ProxyEditorViewModel(
    private val repository: AgentRepository,
    private val proxyId: String?,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ProxyEditorUiState(isEditing = proxyId != null))
    private val mutableSavedEvents = Channel<Unit>(Channel.BUFFERED)
    private val mutableTestSucceededEvents = Channel<Unit>(Channel.BUFFERED)

    val state: StateFlow<ProxyEditorUiState> = mutableState
    val savedEvents = mutableSavedEvents.receiveAsFlow()
    val testSucceededEvents = mutableTestSucceededEvents.receiveAsFlow()

    init {
        viewModelScope.launch {
            repository.serverSettings.collect { settings ->
                val servers = settings.gateways
                mutableState.update { current ->
                    current.copy(
                        servers = servers,
                        testServerId = current.testServerId?.takeIf { id -> servers.any { it.id == id } }
                            ?: servers.firstOrNull()?.id,
                    )
                }
            }
        }
        if (proxyId == null) {
            mutableState.update { it.copy(isLoading = false) }
        } else {
            load(proxyId)
        }
    }

    fun updateName(value: String) = edit { copy(name = value) }
    fun updateType(value: ProxyType) = edit {
        if (type == value) this else copy(
            type = value,
            port = if (port.isBlank()) defaultPort(value) else port,
            credential = "",
            clearCredential = credentialConfigured || clearCredential,
            credentialConfigured = false,
        )
    }
    fun updateHttpUrl(value: String) = edit { copy(httpUrl = value) }
    fun updateHttpAuthentication(value: HttpProxyAuthentication) = edit {
        if (httpAuthentication == value) this else copy(
            httpAuthentication = value,
            credential = "",
            clearCredential = credentialConfigured || clearCredential,
            credentialConfigured = false,
        )
    }
    fun updateHttpUsername(value: String) = edit { copy(httpUsername = value) }
    fun updateHttpHeaders(value: String) = edit { copy(httpHeaders = value) }
    fun updateHttpTlsPolicy(value: ProxyTlsPolicy) = edit { copy(httpTlsPolicy = value) }
    fun updateHost(value: String) = edit { copy(host = value) }
    fun updatePort(value: String) = edit { copy(port = value.filter(Char::isDigit)) }
    fun updateSocksAuthentication(value: Socks5Authentication) = edit {
        if (socksAuthentication == value) this else copy(
            socksAuthentication = value,
            credential = "",
            clearCredential = credentialConfigured || clearCredential,
            credentialConfigured = false,
        )
    }
    fun updateSocksUsername(value: String) = edit { copy(socksUsername = value) }
    fun updateSocksDnsResolution(value: Socks5DnsResolution) = edit { copy(socksDnsResolution = value) }
    fun updateSshUsername(value: String) = edit { copy(sshUsername = value) }
    fun updateSshAuthentication(value: SshAuthentication) = edit {
        if (sshAuthentication == value) this else copy(
            sshAuthentication = value,
            credential = "",
            clearCredential = credentialConfigured || clearCredential,
            credentialConfigured = false,
        )
    }
    fun updatePrivateKeyUri(value: String) = edit { copy(privateKeyUri = value) }
    fun reportPrivateKeySelectionError(error: Throwable) = edit {
        copy(errorMessage = error.toUserFacingError("无法保存私钥访问权限"))
    }
    fun updateCredential(value: String) = edit {
        copy(credential = value, clearCredential = if (value.isNotEmpty()) false else clearCredential)
    }
    fun clearOptionalCredential() = edit {
        copy(credential = "", credentialConfigured = false, clearCredential = true)
    }
    fun updateTimeoutSeconds(value: String) = edit { copy(timeoutSeconds = value.filter(Char::isDigit)) }
    fun updateKeepAliveSeconds(value: String) = edit { copy(keepAliveSeconds = value.filter(Char::isDigit)) }
    fun updateKeepAliveMaxFailures(value: String) = edit { copy(keepAliveMaxFailures = value.filter(Char::isDigit)) }
    fun updateTestServer(value: String) = edit { copy(testServerId = value) }

    fun save() {
        val snapshot = mutableState.value
        if (!snapshot.canSave) return
        viewModelScope.launch {
            mutableState.update { it.copy(isSaving = true, errorMessage = null) }
            runSuspendCatching {
                repository.saveProxy(proxyId, snapshot.name, snapshot.draft())
            }.onSuccess {
                mutableSavedEvents.send(Unit)
            }.onFailure { error ->
                mutableState.update { it.copy(errorMessage = error.toUserFacingError("保存代理失败")) }
            }
            mutableState.update { it.copy(isSaving = false) }
        }
    }

    fun test() {
        val snapshot = mutableState.value
        if (!snapshot.canTest) return
        val target = snapshot.testServerId ?: return
        mutableState.update { it.copy(isTesting = true, pendingHostKey = null, errorMessage = null) }
        viewModelScope.launch {
            runSuspendCatching { repository.testProxy(proxyId, target, snapshot.draft()) }
                .onSuccess(::handleTestResult)
                .onFailure(::showTestFailure)
            mutableState.update { it.copy(isTesting = false) }
        }
    }

    fun confirmHostKey() {
        val pending = mutableState.value.pendingHostKey ?: return
        edit {
            copy(
                sshHostKey = pending.observed.copy(confirmedAtMillis = System.currentTimeMillis()),
                pendingHostKey = null,
            )
        }
        test()
    }

    fun dismissHostKey() = edit { copy(pendingHostKey = null) }

    fun removeHostKey() = edit { copy(sshHostKey = null) }

    fun clearError() = edit { copy(errorMessage = null) }

    private fun handleTestResult(result: ProxyTestResult) {
        when (result) {
            ProxyTestResult.Succeeded -> viewModelScope.launch { mutableTestSucceededEvents.send(Unit) }
            is ProxyTestResult.HostKeyConfirmationRequired -> mutableState.update {
                it.copy(pendingHostKey = result)
            }
        }
    }

    private fun showTestFailure(error: Throwable) {
        mutableState.update { it.copy(errorMessage = error.toUserFacingError("测试代理失败")) }
    }

    private fun load(id: String) {
        viewModelScope.launch {
            runSuspendCatching { repository.proxies.first { proxies -> proxies.any { it.id == id } }.single { it.id == id } }
                .onSuccess { profile -> mutableState.update { it.from(profile) } }
                .onFailure { error ->
                    mutableState.update {
                        it.copy(isLoading = false, errorMessage = error.toUserFacingError("加载代理失败"))
                    }
                }
        }
    }

    private fun edit(transform: ProxyEditorUiState.() -> ProxyEditorUiState) {
        mutableState.update { previous ->
            val next = previous.transform()
            if (previous.host != next.host || previous.port != next.port || previous.type != next.type) {
                next.copy(sshHostKey = null, pendingHostKey = null)
            } else next
        }
    }

    companion object {
        fun factory(repository: AgentRepository, proxyId: String?): ViewModelProvider.Factory = viewModelFactory {
            initializer { ProxyEditorViewModel(repository, proxyId) }
        }
    }
}

internal fun ProxyEditorUiState.draft() = ProxyDraft(configuration(), credential, clearCredential, sshHostKey)

private fun ProxyEditorUiState.configuration(): ProxyConfiguration {
    val timeoutMillis = requireNotNull(timeoutSeconds.toLongOrNull()) { "请输入连接超时" } * 1_000
    return when (type) {
        ProxyType.HTTP_CONNECT -> ProxyConfiguration.HttpConnect(
            url = httpUrl,
            authentication = httpAuthentication,
            username = httpUsername.takeIf(String::isNotBlank),
            headers = parseProxyHeaders(httpHeaders),
            connectTimeoutMillis = timeoutMillis,
            tlsPolicy = httpTlsPolicy,
        )
        ProxyType.SOCKS5 -> ProxyConfiguration.Socks5(
            host = host,
            port = requireNotNull(port.toIntOrNull()) { "请输入代理端口" },
            authentication = socksAuthentication,
            username = socksUsername.takeIf(String::isNotBlank),
            dnsResolution = socksDnsResolution,
            connectTimeoutMillis = timeoutMillis,
        )
        ProxyType.SSH -> ProxyConfiguration.Ssh(
            host = host,
            port = requireNotNull(port.toIntOrNull()) { "请输入 SSH 端口" },
            username = sshUsername,
            authentication = sshAuthentication,
            privateKeyUri = privateKeyUri,
            connectTimeoutMillis = timeoutMillis,
            keepAliveIntervalMillis = requireNotNull(keepAliveSeconds.toIntOrNull()) { "请输入 SSH 保活间隔" } * 1_000,
            keepAliveMaxFailures = requireNotNull(keepAliveMaxFailures.toIntOrNull()) { "请输入 SSH 保活失败次数" },
        )
    }
}

private fun ProxyEditorUiState.from(profile: ProxyProfile): ProxyEditorUiState {
    val base = copy(
        isLoading = false,
        name = profile.name,
        credentialConfigured = profile.credentialConfigured,
        sshHostKey = profile.sshHostKey,
    )
    return when (val configuration = profile.configuration) {
        is ProxyConfiguration.HttpConnect -> base.copy(
            type = ProxyType.HTTP_CONNECT,
            httpUrl = configuration.url,
            httpAuthentication = configuration.authentication,
            httpUsername = configuration.username.orEmpty(),
            httpHeaders = configuration.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" },
            httpTlsPolicy = configuration.tlsPolicy,
            timeoutSeconds = (configuration.connectTimeoutMillis / 1_000).toString(),
        )
        is ProxyConfiguration.Socks5 -> base.copy(
            type = ProxyType.SOCKS5,
            host = configuration.host,
            port = configuration.port.toString(),
            socksAuthentication = configuration.authentication,
            socksUsername = configuration.username.orEmpty(),
            socksDnsResolution = configuration.dnsResolution,
            timeoutSeconds = (configuration.connectTimeoutMillis / 1_000).toString(),
        )
        is ProxyConfiguration.Ssh -> base.copy(
            type = ProxyType.SSH,
            host = configuration.host,
            port = configuration.port.toString(),
            sshUsername = configuration.username,
            sshAuthentication = configuration.authentication,
            privateKeyUri = configuration.privateKeyUri,
            timeoutSeconds = (configuration.connectTimeoutMillis / 1_000).toString(),
            keepAliveSeconds = (configuration.keepAliveIntervalMillis / 1_000).toString(),
            keepAliveMaxFailures = configuration.keepAliveMaxFailures.toString(),
        )
    }
}

private fun defaultPort(type: ProxyType): String = when (type) {
    ProxyType.HTTP_CONNECT -> "8080"
    ProxyType.SOCKS5 -> "1080"
    ProxyType.SSH -> "22"
}
