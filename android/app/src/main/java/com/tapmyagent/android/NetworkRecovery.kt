package com.tapmyagent.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.util.runSuspendCatching
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun ConnectionStatus?.canRecover(): Boolean =
    this == ConnectionStatus.Disconnected || this is ConnectionStatus.Failed && retryable

// Application lifetime, matching the repository and its shared WebSocket.
internal class NetworkRecovery(context: Context, repository: AgentRepository, scope: CoroutineScope) {
    private val epoch = MutableStateFlow(0L)

    fun wake() = epoch.update { it + 1 }

    init {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = wake()
            override fun onLost(network: Network) = wake()
        }
        // Some Android compatibility layers disallow network callbacks. Socket failure
        // and foreground signals still trigger the same bounded retry policy.
        runCatching { manager.registerDefaultNetworkCallback(callback) }
        scope.launch {
            combine(repository.activeServerId, epoch) { id, _ -> id }.collectLatest { id ->
                if (id == null) return@collectLatest
                repository.connectionStatuses.map { it[id].canRecover() }.distinctUntilChanged().collect { retry ->
                    if (!retry) return@collect
                    for (wait in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L)) {
                        delay(wait)
                        if (repository.activeServerId.value != id ||
                            !repository.connectionStatuses.value[id].canRecover()) break
                        if (runSuspendCatching { repository.recover(id) }.isSuccess) break
                    }
                }
            }
        }
    }
}
