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
    val engine: com.tapmyagent.android.domain.Engine = com.tapmyagent.android.domain.Engine.CODEX,
    val name: String = "",
    val endpoint: String = "",
    val token: String = "",
    val proxies: List<ProxyProfile> = emptyList(),
    val proxyId: String? = null,
    val isReady: Boolean = !isEditing,
    val isLoading: Boolean = isEditing,
    val isSaving: Boolean = false,
    val isTesting: Boolean = false,
    val pendingHostKey: ProxyTestResult.HostKeyConfirmationRequired? = null,
    val errorMessage: UserFacingError? = null,
) {
    val isPairing: Boolean get() = !isEditing && engine == com.tapmyagent.android.domain.Engine.AGY
    val isPaired: Boolean get() = isEditing && (endpoint.endsWith("/agy") || endpoint.endsWith("/codex")) && endpoint.contains(":${BuildConfig.MAC_PORT}/")

    val isBusy: Boolean
        get() = isSaving || isTesting

    val canSave: Boolean
        get() = isReady && !isBusy && name.isNotBlank() && endpoint.isNotBlank() && token.isNotBlank()

    val canTest: Boolean
        get() = isReady && !isBusy && endpoint.isNotBlank() && token.isNotBlank()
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

    fun selectEngine(engine: com.tapmyagent.android.domain.Engine) {
        mutableState.update {
            if (it.isEditing || it.engine == engine || it.isBusy) it else it.copy(
                engine = engine, token = "", proxyId = null, name = if (engine == com.tapmyagent.android.domain.Engine.AGY) "我的 Mac" else "",
                endpoint = if (engine == com.tapmyagent.android.domain.Engine.AGY) BuildConfig.MAC_ENDPOINT else "",
                errorMessage = null, pendingHostKey = null,
            )
        }
    }

    fun updateName(name: String) {
        mutableState.update { it.copy(name = name) }
    }

    fun updateEndpoint(endpoint: String) {
        mutableState.update { it.copy(endpoint = endpoint) }
    }

    fun updateToken(token: String) {
        mutableState.update { it.copy(token = token) }
    }

    fun updateProxy(proxyId: String?) {
        mutableState.update { it.copy(proxyId = proxyId, pendingHostKey = null) }
    }

    fun save() {
        val snapshot = mutableState.value
        if (!snapshot.canSave) return
        viewModelScope.launch {
            mutableState.update { it.copy(isSaving = true, errorMessage = null) }
            val result = runSuspendCatching {
                if (snapshot.isPairing) {
                    repository.pairMac(snapshot.name, snapshot.endpoint, snapshot.token)
                } else if (serverId == null) {
                    repository.addServer(snapshot.name, snapshot.endpoint, snapshot.token, snapshot.proxyId, snapshot.engine)
                } else {
                    repository.updateServer(serverId, snapshot.name, snapshot.endpoint, snapshot.token, snapshot.proxyId)
                }
            }
            val error = result.exceptionOrNull()
            if (error == null) {
                mutableEvents.send(Unit)
            } else {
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
                repository.testServerConnection(snapshot.endpoint, snapshot.token, snapshot.proxyId, snapshot.engine)
            }.onSuccess { result ->
                when (result) {
                    ProxyTestResult.Succeeded -> mutableTestSucceededEvents.send(Unit)
                    is ProxyTestResult.HostKeyConfirmationRequired -> mutableState.update {
                        if (it.proxyId == snapshot.proxyId) it.copy(pendingHostKey = result) else it
                    }
                }
            }.onFailure { error ->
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
            runSuspendCatching { repository.serverConnectionDetails(id) }
                .onSuccess { details ->
                    mutableState.update {
                        it.copy(
                            name = details.profile.name,
                            engine = details.profile.engine,
                            endpoint = details.profile.webSocketUrl,
                            token = details.token,
                            proxyId = details.profile.proxyId,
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
