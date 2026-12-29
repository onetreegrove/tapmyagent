package com.tapmyagent.android.ui.screens.servers

import com.tapmyagent.android.BuildConfig
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.ProxyProfile
import com.tapmyagent.android.domain.ProxyTestResult
import com.tapmyagent.android.domain.UserFacingError
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ServerEditorUiState(
    val isEditing: Boolean,
    val name: String = "",
    val endpoint: String = BuildConfig.GATEWAY_ENDPOINT,
    val pairingCode: String = "",
    val proxies: List<ProxyProfile> = emptyList(),
    val proxyId: String? = null,
    val isReady: Boolean = !isEditing,
    val isLoading: Boolean = isEditing,
    val isSaving: Boolean = false,
    val isTesting: Boolean = false,
    val pendingCertificate: String? = null,
    val confirmedCertificate: String? = null,
    val resumeSave: Boolean = false,
    val pendingHostKey: ProxyTestResult.HostKeyConfirmationRequired? = null,
    val errorMessage: UserFacingError? = null,
) {
    val isBusy: Boolean
        get() = isSaving || isTesting

    val canSave: Boolean
        get() = canTest && name.isNotBlank()

    val canTest: Boolean
        get() = isReady && !isBusy && endpoint.isNotBlank() && (isEditing || pairingCode.trim().matches(Regex("[a-f0-9]{32}")))
}

class ServerEditorViewModel(
    private val repository: AgentRepository,
    private val serverId: String?,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ServerEditorUiState(isEditing = serverId != null))
    private val mutableEvents = Channel<Unit>(Channel.BUFFERED)
    private val mutableTestSucceededEvents = Channel<Unit>(Channel.BUFFERED)

    val state: StateFlow<ServerEditorUiState> = mutableState
    val savedEvents = mutableEvents.receiveAsFlow()
    val testSucceededEvents = mutableTestSucceededEvents.receiveAsFlow()

    init {
        viewModelScope.launch {
            repository.proxies.collect { proxies ->
                mutableState.update { state ->
                    state.copy(
                        proxies = proxies,
                        proxyId = state.proxyId?.takeIf { id -> proxies.any { it.id == id } },
                    )
                }
            }
        }
        serverId?.let(::loadServer)
    }

    fun updateName(name: String) {
        mutableState.update { it.copy(name = name) }
    }

    fun updateEndpoint(endpoint: String) {
        mutableState.update { it.copy(endpoint = endpoint, pendingCertificate = null, confirmedCertificate = null) }
    }

    fun updateCode(code: String) {
        mutableState.update { it.copy(pairingCode = code) }
    }

    fun updateProxy(proxyId: String?) {
        mutableState.update { it.copy(proxyId = proxyId, pendingHostKey = null, pendingCertificate = null, confirmedCertificate = null) }
    }

    private suspend fun offerCertificate(snapshot: ServerEditorUiState, error: Throwable, save: Boolean): Boolean {
        if (serverId != null || snapshot.confirmedCertificate != null ||
            generateSequence(error) { it.cause }.none { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException }
        ) return false
        val fingerprint = runSuspendCatching {
            repository.inspectCertificate(snapshot.endpoint, snapshot.proxyId)
        }.getOrNull() ?: return false
        mutableState.update {
            if (it.endpoint == snapshot.endpoint && it.proxyId == snapshot.proxyId)
                it.copy(pendingCertificate = fingerprint, resumeSave = save) else it
        }
        return true
    }

    fun dismissCertificate() = mutableState.update { it.copy(pendingCertificate = null) }

    fun confirmCertificate() {
        val snapshot = mutableState.value
        val pin = snapshot.pendingCertificate ?: return
        mutableState.value = snapshot.copy(pendingCertificate = null, confirmedCertificate = pin)
        if (snapshot.resumeSave) save() else testConnection()
    }

    fun save() {
        val snapshot = mutableState.value
        if (!snapshot.canSave) return
        viewModelScope.launch {
            mutableState.update { it.copy(isSaving = true, errorMessage = null) }
            val result = runSuspendCatching {
                if (serverId == null) {
                    repository.pairGateway(snapshot.name, snapshot.endpoint, snapshot.pairingCode, snapshot.proxyId, snapshot.confirmedCertificate)
                } else {
                    repository.updateGateway(serverId, snapshot.name, snapshot.proxyId)
                }
            }
            val error = result.exceptionOrNull()
            if (error == null) {
                mutableEvents.send(Unit)
            } else if (!offerCertificate(snapshot, error, true)) {
                val summary = if (serverId == null) "添加服务器失败" else "编辑服务器失败"
                mutableState.update { it.copy(errorMessage = error.toUserFacingError(summary)) }
            }
            mutableState.update { it.copy(isSaving = false) }
        }
    }

    fun testConnection() = runTest(confirm = false)

    fun dismissHostKey() = mutableState.update { it.copy(pendingHostKey = null) }

    fun confirmHostKey() = runTest(confirm = true)

    private fun runTest(confirm: Boolean) {
        val snapshot = mutableState.value
        if (!snapshot.canTest) return
        val pending = if (confirm) snapshot.pendingHostKey ?: return else null
        mutableState.update { it.copy(isTesting = true, pendingHostKey = null, errorMessage = null) }
        viewModelScope.launch {
            runSuspendCatching {
                if (pending != null) {
                    repository.confirmSshHostKey(requireNotNull(snapshot.proxyId) { "代理已移除" }, pending.observed)
                }
                if (serverId != null) repository.testGateway(serverId, snapshot.proxyId)
                else repository.testPairing(snapshot.endpoint, snapshot.pairingCode, snapshot.proxyId, snapshot.confirmedCertificate)
            }.onSuccess { result ->
                when (result) {
                    ProxyTestResult.Succeeded -> mutableTestSucceededEvents.send(Unit)
                    is ProxyTestResult.HostKeyConfirmationRequired -> mutableState.update {
                        if (it.proxyId == snapshot.proxyId) it.copy(pendingHostKey = result) else it
                    }
                }
            }.onFailure { error ->
                if (offerCertificate(snapshot, error, false)) return@onFailure
                mutableState.update {
                    it.copy(errorMessage = error.toUserFacingError("测试服务器连接失败"))
                }
            }
            mutableState.update { it.copy(isTesting = false) }
        }
    }

    fun clearError() {
        mutableState.update { it.copy(errorMessage = null) }
    }

    private fun loadServer(id: String) {
        viewModelScope.launch {
            runSuspendCatching { repository.gateway(id) }
                .onSuccess { details ->
                    mutableState.update {
                        it.copy(
                            name = details.name,
                            endpoint = details.root,
                            proxyId = details.proxyId,
                            isReady = true,
                            isLoading = false,
                        )
                    }
                }
                .onFailure { error ->
                    mutableState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.toUserFacingError("加载服务器失败"),
                        )
                    }
                }
        }
    }

    companion object {
        fun factory(repository: AgentRepository, serverId: String?): ViewModelProvider.Factory = viewModelFactory {
            initializer { ServerEditorViewModel(repository, serverId) }
        }
    }
}
