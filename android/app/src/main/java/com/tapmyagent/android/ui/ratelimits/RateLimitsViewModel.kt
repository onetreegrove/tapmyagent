package com.tapmyagent.android.ui.ratelimits

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.tapmyagent.android.domain.AccountRateLimits
import com.tapmyagent.android.domain.AccountUsage
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.UserFacingError
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

data class RateLimitsUiState(
    val rateLimits: AccountRateLimits? = null,
    val usage: AccountUsage? = null,
    val partialHistory: Boolean = false,
    val updatedAt: Long? = null,
    val isRefreshing: Boolean = false,
    val isResetting: Boolean = false,
    val errorMessage: UserFacingError? = null,
    val usageErrorMessage: UserFacingError? = null,
    val resetMessage: String? = null,
    val resetErrorMessage: UserFacingError? = null,
)

class RateLimitsViewModel(
    private val repository: AgentRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow<Map<String, RateLimitsUiState>>(emptyMap())
    private val refreshJobs = mutableMapOf<String, Job>()
    private val resetJobs = mutableMapOf<String, Job>()
    private val refreshGenerations = mutableMapOf<String, Long>()
    private val observedRevisions = mutableMapOf<String, Long>()

    val state: StateFlow<Map<String, RateLimitsUiState>> = mutableState

    init {
        viewModelScope.launch {
            repository.rateLimitRevisions.collect { revisions ->
                revisions.forEach { (serverId, revision) ->
                    val previous = observedRevisions.put(serverId, revision) ?: 0L
                    if (revision > previous && mutableState.value.containsKey(serverId)) {
                        refresh(serverId)
                    }
                }
            }
        }
    }

    fun refresh(serverId: String, force: Boolean = false) {
        val desktop = repository.servers.value.firstOrNull { it.id == serverId }?.engine?.capabilities?.desktopQuota == true
        if (desktop && refreshJobs[serverId]?.isActive == true) return
        refreshJobs.remove(serverId)?.cancel()
        val generation = (refreshGenerations[serverId] ?: 0L) + 1L
        refreshGenerations[serverId] = generation
        mutableState.update { current ->
            current + (serverId to current.getOrDefault(serverId, RateLimitsUiState()).copy(
                isRefreshing = true,
                errorMessage = null,
                usageErrorMessage = null,
                resetMessage = null,
                resetErrorMessage = null,
            ))
        }
        refreshJobs[serverId] = viewModelScope.launch {
            if (desktop) {
                val result = runSuspendCatching { repository.desktopQuota(serverId, force) }
                if (refreshGenerations[serverId] == generation) {
                    mutableState.update { current ->
                        val previous = current.getOrDefault(serverId, RateLimitsUiState())
                        val snapshot = result.getOrNull()
                        current + (serverId to if (snapshot != null) RateLimitsUiState(
                            rateLimits = snapshot.limits,
                            usage = snapshot.usage,
                            partialHistory = snapshot.partial,
                            updatedAt = snapshot.updatedAt,
                        ) else previous.copy(
                            isRefreshing = false,
                            errorMessage = UserFacingError("无法读取额度，请在 Mac 检查 agy usage --json"),
                        ))
                    }
                    refreshJobs.remove(serverId)
                }
                return@launch
            }
            val rateLimitsResult = async { runSuspendCatching { repository.rateLimits(serverId) } }
            val usageResult = async { runSuspendCatching { repository.accountUsage(serverId) } }
            val rateLimits = rateLimitsResult.await()
            val usage = usageResult.await()
            if (refreshGenerations[serverId] == generation) {
                mutableState.update { current ->
                    val previous = current.getOrDefault(serverId, RateLimitsUiState())
                    current + (serverId to previous.copy(
                        rateLimits = rateLimits.getOrElse { previous.rateLimits },
                        usage = usage.getOrElse { previous.usage },
                        updatedAt = if (rateLimits.isSuccess) Instant.now().epochSecond else previous.updatedAt,
                        isRefreshing = false,
                        errorMessage = rateLimits.exceptionOrNull()?.toUserFacingError("无法刷新额度"),
                        usageErrorMessage = usage.exceptionOrNull()?.toUserFacingError("无法刷新 Token 用量"),
                    ))
                }
            }
            if (refreshGenerations[serverId] == generation) refreshJobs.remove(serverId)
        }
    }

    fun consumeRateLimitReset(serverId: String, creditId: String?) {
        if (resetJobs[serverId]?.isActive == true) return
        mutableState.update { current ->
            current + (serverId to current.getOrDefault(serverId, RateLimitsUiState()).copy(
                isResetting = true,
                resetMessage = null,
                resetErrorMessage = null,
            ))
        }
        resetJobs[serverId] = viewModelScope.launch {
            runSuspendCatching { repository.consumeRateLimitReset(serverId, creditId) }
                .onSuccess { result ->
                    refresh(serverId)
                    mutableState.update { current ->
                        current + (serverId to current.getOrDefault(serverId, RateLimitsUiState()).copy(
                            resetMessage = result.message,
                        ))
                    }
                }
                .onFailure { error ->
                    mutableState.update { current ->
                        current + (serverId to current.getOrDefault(serverId, RateLimitsUiState()).copy(
                            resetErrorMessage = error.toUserFacingError("无法重置限额"),
                        ))
                    }
                }
            mutableState.update { current ->
                current + (serverId to current.getOrDefault(serverId, RateLimitsUiState()).copy(
                    isResetting = false,
                ))
            }
            resetJobs.remove(serverId)
        }
    }

    override fun onCleared() {
        refreshJobs.values.forEach(Job::cancel)
        resetJobs.values.forEach(Job::cancel)
    }

    companion object {
        fun factory(repository: AgentRepository): ViewModelProvider.Factory = viewModelFactory {
            initializer { RateLimitsViewModel(repository) }
        }
    }
}
