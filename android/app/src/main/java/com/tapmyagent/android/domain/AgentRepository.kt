package com.tapmyagent.android.domain

import android.util.Log
import com.tapmyagent.android.data.local.ServerSettings
import com.tapmyagent.android.data.local.ServerStore
import com.tapmyagent.android.data.remote.AccountFeatureMapper
import com.tapmyagent.android.data.remote.AppServerApi
import com.tapmyagent.android.data.remote.AppServerClientFactory
import com.tapmyagent.android.data.remote.AppServerConnection
import com.tapmyagent.android.data.remote.approvalResponse
import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.RuntimeStatusMapper
import com.tapmyagent.android.data.remote.ProtocolException
import com.tapmyagent.android.data.remote.RpcException
import com.tapmyagent.android.data.remote.ServerEvent
import com.tapmyagent.android.data.remote.StableFeatureApi
import com.tapmyagent.android.data.remote.StableRpcMethod
import com.tapmyagent.android.data.remote.ThreadSnapshot
import com.tapmyagent.android.data.remote.optionalString
import com.tapmyagent.android.data.remote.isTransientConnectionFailure
import com.tapmyagent.android.data.remote.requiredArray
import com.tapmyagent.android.data.remote.requiredObject
import com.tapmyagent.android.data.remote.requiredString
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

class AgentRepository internal constructor(
    private val serverStore: ServerStore,
    clientFactory: AppServerClientFactory,
    private val applicationScope: CoroutineScope,
    private val notifyConversation: (ConversationNotification) -> Unit = {},
    receipts: ReceiptStore,
) {
    internal val permissionStore = serverStore.permissions
    private val delivery = MessageDelivery(receipts)
    private val receiptDelivery = ReceiptDelivery(receipts)
    internal val resendPrompt = delivery.prompt
    private val conversationLocks = ConversationLocks<ConversationKey>()
    private val conversations = ConcurrentHashMap<ConversationKey, MutableStateFlow<ConversationState>>()
    private val conversationLeases = ConversationLeaseRegistry<ConversationKey>()
    private val pendingResumeGoalSnapshots = ConcurrentHashMap.newKeySet<ConversationKey>()
    private val pendingItemUpdates = ConcurrentHashMap<ItemRoute, MutableList<PendingItemUpdate>>()
    private val pendingRequestRoutes = ConcurrentHashMap<String, PendingRequestRoute>()
    private val asyncQuestionNotifications = AsyncQuestionNotifications()
    private val conversationEventBuffers = ConcurrentHashMap<ConversationKey, ConversationEventBuffer>()
    private val terminals = BackgroundTerminalSync<ConversationKey>()
    private val historyPagingMutexes = ConcurrentHashMap<ConversationKey, Mutex>()
    private val subAgentMonitors = ConcurrentHashMap<ConversationKey, CopyOnWriteArraySet<SubAgentMonitor>>()
    private val runtimeQueueRefreshes = ConcurrentHashMap<ConversationKey, RuntimeQueueRefresh>()
    private val goalRevisions = ConcurrentHashMap<ConversationKey, AtomicLong>()
    private val mutableConnectionStatuses = MutableStateFlow<Map<String, ConnectionStatus>>(emptyMap())
    private val mutableThreadRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val mutableFeatureRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val mutableRateLimitRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val mutableServerNotices = MutableStateFlow<Map<String, List<ConversationNotice>>>(emptyMap())
    private val threadAttentionRevision = AtomicLong()
    private val mutableThreadAttention = MutableStateFlow<Map<String, Map<String, ThreadAttentionState>>>(emptyMap())
    private val connections = ConnectionCoordinator(
        scope = applicationScope,
        isAvailable = { managed ->
            managed.connection.status.value is ConnectionStatus.Connected
        },
        openConnection = ::establishConnection,
        closeConnection = ::closeManagedConnection,
        onConnecting = { serverId ->
            clearConnectionState(serverId)
            mutableConnectionStatuses.updateValue(serverId, ConnectionStatus.Connecting)
        },
        onConnected = { serverId, managed ->
            managed.observers = observeConnection(serverId, managed)
            mutableConnectionStatuses.updateValue(serverId, ConnectionStatus.Connected)
        },
        onFailed = { serverId, error ->
            mutableConnectionStatuses.updateValue(
                serverId,
                ConnectionStatus.Failed(error.toUserFacingError("连接服务器失败"), error.isTransientConnectionFailure()),
            )
        },
        onCancelled = { serverId ->
            mutableConnectionStatuses.updateValue(serverId, ConnectionStatus.Disconnected)
        },
    )

    val serverSettings: StateFlow<ServerSettings> = serverStore.settings.stateIn(
        scope = applicationScope,
        started = SharingStarted.Eagerly,
        initialValue = ServerSettings(gateways = emptyList(), proxies = emptyList(), activeServerId = null),
    )
    val servers: StateFlow<List<ServerProfile>> = serverSettings
        .map { it.servers }
        .stateIn(applicationScope, SharingStarted.Eagerly, emptyList())
    val proxies: StateFlow<List<ProxyProfile>> = serverSettings
        .map { it.proxies }
        .stateIn(applicationScope, SharingStarted.Eagerly, emptyList())
    val activeServerId: StateFlow<String?> = serverSettings
        .map { it.activeServerId }
        .stateIn(applicationScope, SharingStarted.Eagerly, null)
    val connectionStatuses: StateFlow<Map<String, ConnectionStatus>> = mutableConnectionStatuses
    val threadRevisions: StateFlow<Map<String, Long>> = mutableThreadRevisions
    val featureRevisions: StateFlow<Map<String, Long>> = mutableFeatureRevisions
    val rateLimitRevisions: StateFlow<Map<String, Long>> = mutableRateLimitRevisions
    val serverNotices: StateFlow<Map<String, List<ConversationNotice>>> = mutableServerNotices
    val threadAttention: StateFlow<Map<String, Map<String, ThreadAttentionState>>> = mutableThreadAttention

    private val profiles = ServerProfiles(serverStore, serverSettings, clientFactory, applicationScope, ::reconnectProxyServers)

    suspend fun inspectCertificate(endpoint: String, proxyId: String?) = profiles.inspect(endpoint, proxyId)

    suspend fun pairGateway(name: String, endpoint: String, code: String, proxyId: String?, pin: String? = null) =
        profiles.pair(name, endpoint, code, proxyId, pin)

    suspend fun gateway(id: String): GatewayProfile =
        serverStore.settings.first().gateways.singleOrNull { it.id == id } ?: error("服务器不存在")

    suspend fun testPairing(endpoint: String, code: String, proxyId: String?, pin: String? = null) = profiles.testPairing(endpoint, code, proxyId, pin)

    suspend fun testGateway(id: String, proxyId: String?) = profiles.testGateway(id, proxyId)

    suspend fun refreshGateway(id: String) = profiles.discover(gateway(id))

    private val catalogErrors = MutableStateFlow<Set<String>>(emptySet())
    val unavailableGateways: StateFlow<Set<String>> = catalogErrors

    internal suspend fun watchGateway(id: String) {
        var wait = 1000L
        while (true) {
            runSuspendCatching {
                profiles.discover(gateway(id), subscribe = true, onReady = {
                    wait = 1000L
                    catalogErrors.update { it - id }
                })
            }
            catalogErrors.update { it + id }
            kotlinx.coroutines.delay(wait)
            wait = (wait * 2).coerceAtMost(30000L)
        }
    }

    init {
        // Keep live sockets aligned with discovery without deleting drafts on temporary outages.
        applicationScope.launch {
            var previous = emptyList<ServerProfile>()
            servers.collect { current ->
                previous.forEach { old ->
                    val target = current.find { it.id == old.id }
                    if (target == null || !target.engine.available) {
                        connections.close(old.id)
                        clearConnectionState(old.id)
                    } else if (target.engine != old.engine) {
                        connections.current(old.id)?.connection?.verifyEngine(target.engine)
                        bumpThreadRevision(old.id)
                    }
                }
                previous = current
            }
        }
    }

    suspend fun updateGateway(id: String, name: String, proxyId: String?) {
        val normalized = name.trim()
        require(normalized.isNotEmpty()) { "请输入服务器名称" }
        val old = gateway(id)
        serverStore.updateGateway(id, normalized, proxyId)
        val updated = gateway(id)
        updated.targets.forEach { profile ->
            conversations.entries.filter { it.key.serverId == profile.id }.forEach { (_, conversation) ->
                conversation.updateState { it.copy(serverName = profile.name) }
            }
            if (old.proxyId != proxyId) {
                val reconnect = serverStore.settings.first().activeServerId == profile.id || connections.current(profile.id) != null
                connections.close(profile.id)
                clearConnectionState(profile.id)
                if (reconnect && profile.engine.available) applicationScope.launch { runSuspendCatching { connect(profile.id) } }
            }
        }
    }

    suspend fun selectServer(serverId: String) {
        val previousServerId = serverStore.settings.first().activeServerId
        serverStore.selectServer(serverId)
        if (previousServerId != null && previousServerId != serverId) {
            connections.cancelAttempt(previousServerId)
        }
        connect(serverId)
    }

    suspend fun removeGateway(id: String): Set<String> {
        val scopes = serverStore.removeGateway(id)
        catalogErrors.update { it - id }
        scopes.forEach { removeTarget(it) }
        return scopes
    }

    private suspend fun removeTarget(serverId: String) {
        outboxes.keys.filter { it.serverId == serverId }.forEach { outboxes.remove(it)?.stop() }
        connections.close(serverId)
        clearConnectionState(serverId)
        conversations.keys.filter { it.serverId == serverId }.forEach { conversations.remove(it) }
        pendingItemUpdates.keys.removeIf { it.serverId == serverId }
        conversationEventBuffers.keys.removeIf { it.serverId == serverId }
        terminals.buffers.keys.removeIf { it.serverId == serverId }
        historyPagingMutexes.keys.removeIf { it.serverId == serverId }
        mutableThreadAttention.update { it - serverId }
        serverStore.tasks.clear(serverId)
        cache.clear(serverId, forget = true)
    }

    internal suspend fun saveProxy(proxyId: String?, name: String, draft: ProxyDraft) =
        profiles.saveProxy(proxyId, name, draft)

    suspend fun removeProxy(proxyId: String) = profiles.removeProxy(proxyId)

    internal suspend fun testProxy(proxyId: String?, serverId: String, draft: ProxyDraft) =
        profiles.testProxy(proxyId, serverId, draft)

    suspend fun confirmSshHostKey(proxyId: String, observed: SshHostKeyRecord) =
        profiles.confirmSshHostKey(proxyId, observed)

    private val recoveryAttempts = ConcurrentHashMap<String, AtomicLong>()
    internal fun recoveryCount(serverId: String) = recoveryAttempts[serverId]?.get() ?: 0L

    internal suspend fun recover(serverId: String) {
        recoveryAttempts.computeIfAbsent(serverId) { AtomicLong() }.incrementAndGet()
        connect(serverId)
    }

    suspend fun connect(serverId: String) {
        api(serverId, retryFailed = true)
    }

    internal val tasks get() = serverStore.tasks
    internal val cache get() = serverStore.cache
    internal suspend fun search(server: String, params: kotlinx.serialization.json.JsonObject) =
        connections.connection(server, false).connection.request("activity/search", params, timeoutMillis = 60_000).jsonObject

    internal fun activityByProject(serverId: String) = serverStore.tasks.activityByProject(serverId)

    internal fun setActivityByProject(serverId: String, enabled: Boolean) =
        serverStore.tasks.setActivityByProject(serverId, enabled)

    internal fun activityOverrides(serverId: String, byProject: Boolean) =
        serverStore.tasks.activityOverrides(serverId, byProject)

    internal fun setActivityOverrides(serverId: String, byProject: Boolean, overrides: Map<String, Boolean>) =
        serverStore.tasks.setActivityOverrides(serverId, byProject, overrides)

    internal suspend fun activityPage(
        serverId: String,
        cursor: String? = null,
        groupKey: String? = null,
        archived: Boolean = false,
        searchTerm: String = "",
        refresh: Boolean = false,
        focusId: String? = null,
        window: ActivityWindow = ActivityWindow.local(),
        draftIds: Set<String> = emptySet(),
        snapshotId: String? = null,
        knownSnapshot: String? = null,
    ): ActivityPage = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        connections.connection(serverId, false).connection.activityPage(
            cursor, groupKey, archived, searchTerm, refresh, focusId, window, draftIds, snapshotId, knownSnapshot,
        )
    }

    suspend fun taskThreads(serverId: String): List<ThreadSummary> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val target = api(serverId)
            val ids = mutableThreadAttention.value[serverId].orEmpty().keys.toMutableSet()
            ids.addAll(serverStore.tasks.pinned(serverId))
            val watches = serverStore.tasks.watching(serverId)
            ids.addAll(watches.keys)
            collectTaskPages { cursor ->
                val page = target.loadedThreads(cursor)
                page.requiredArray("data").forEach { ids.add((it as JsonPrimitive).content) }
                page.optionalString("nextCursor")
            }
            val results = mutableListOf<ThreadSummary>()
            for (batch in ids.chunked(100)) {
                collectTaskPages { cursor ->
                    val page = target.listThreads(cursor = cursor, limit = 100, includedThreadIds = batch)
                    page.requiredArray("data").forEach {
                        val thread = ProtocolMapper.threadSummary(it.jsonObject)
                        if (thread.id in batch) {
                            val state = conversations[ConversationKey(serverId, thread.id)]?.value
                            val pending = state?.pendingRequests?.firstOrNull()
                            val step = state?.plan?.takeIf { it.turnId == state.activeTurnId }?.steps
                                ?.firstOrNull { it.status == PlanStepStatus.IN_PROGRESS }
                            val approval = pending is PendingServerRequest.Approval || pending is PendingServerRequest.Permissions
                            results.add(thread.copy(
                                activeFlags = if (approval) thread.activeFlags + ThreadActiveFlag.WAITING_APPROVAL else thread.activeFlags,
                                taskDetail = pending?.notificationMessage() ?: step?.text,
                            ))
                        }
                    }
                    page.optionalString("nextCursor")
                }
            }
            val threads = results.distinctBy(ThreadSummary::id)
            // Reconcile only turns this device observed. Do not treat an idle thread as a success.
            val candidates = threads.filter { it.id in watches && it.status != ThreadRuntimeStatus.ACTIVE }
            kotlinx.coroutines.withTimeoutOrNull(4000L) {
                for (thread in candidates.shuffled().take(8)) {
                    val watched = watches.getValue(thread.id)
                    val page = runSuspendCatching {
                        ProtocolMapper.threadTurnPage(target.listThreadTurns(thread.id))
                    }.getOrNull() ?: continue
                    val result = resolvedWatch(watched, page.data) ?: continue
                    finishWatch(serverId, thread.id, watched, result)
                }
            }
            threads
        }

    @Synchronized
    private fun finishWatch(server: String, thread: String, turn: String, result: ConversationTurnStatus) {
        if (serverStore.tasks.currentTurn(server, thread) != turn) return
        serverStore.tasks.watch(server, thread, null)
        val current = mutableThreadAttention.value[server]?.get(thread)?.attention
        if (current == ThreadAttention.NEEDS_INPUT) return
        setThreadAttention(server, thread, when (result) {
            ConversationTurnStatus.COMPLETED -> ThreadAttention.READY
            ConversationTurnStatus.FAILED -> ThreadAttention.FAILED
            else -> null
        })
    }

    suspend fun startConversation(
        serverId: String,
        cwd: String,
        options: ThreadOptions = ThreadOptions(),
        projectId: String? = null,
    ): String {
        require(awaitServer(serverId).engine.capabilities.newThreads) { "此服务仅支持在原会话续聊" }
        val normalizedCwd = cwd.trim()
        require(normalizedCwd.isNotEmpty()) { "请输入服务端项目路径" }
        val snapshot = ProtocolMapper.threadMetadata(api(serverId).startThread(normalizedCwd, options, projectId))
        val profile = awaitServer(serverId)
        val state = snapshot.toConversationState(profile)
        conversations[ConversationKey(serverId, snapshot.summary.id)] = MutableStateFlow(state)
        return snapshot.summary.id
    }

    fun observeSubAgents(serverId: String, threadId: String): Flow<SubAgentsState> = channelFlow {
        val key = ConversationKey(serverId, threadId)
        if (!awaitServer(serverId).engine.capabilities.runtimeTools) return@channelFlow
        val monitor = SubAgentMonitor(this, threadId, object : SubAgentSource {
            override suspend fun listDescendants(): List<ThreadSummary> {
                val result = mutableListOf<ThreadSummary>()
                val cursors = mutableSetOf<String>()
                var cursor: String? = null
                do {
                    val page = api(serverId).listThreads(
                        cursor = cursor,
                        ancestorThreadId = threadId,
                        sourceKinds = setOf(ThreadSourceKind.SUB_AGENT_THREAD_SPAWN),
                        sortKey = ThreadSortKey.CREATED_AT,
                        sortDirection = SortDirection.ASC,
                    )
                    result += page.requiredArray("data").map { ProtocolMapper.threadSummary(it.jsonObject) }
                    cursor = page.optionalString("nextCursor")
                    check(cursor == null || cursors.add(cursor)) { "子 Agent 列表返回了重复的游标" }
                } while (cursor != null)
                return result
            }

            override suspend fun latestTurnStatus(threadId: String): ConversationTurnStatus? =
                ProtocolMapper.threadTurnPage(api(serverId).listThreadTurns(threadId, limit = 1))
                    .data.singleOrNull()?.status
        })
        subAgentMonitors.compute(key) { _, monitors ->
            (monitors ?: CopyOnWriteArraySet()).also { it.add(monitor) }
        }
        try {
            launch {
                connectionStatuses.map { it[serverId] is ConnectionStatus.Connected }
                    .distinctUntilChanged().collect(monitor::setConnected)
            }
            monitor.state.collect { send(it) }
        } finally {
            subAgentMonitors.computeIfPresent(key) { _, monitors ->
                monitors.apply { remove(monitor) }.takeIf { it.isNotEmpty() }
            }
            monitor.close()
        }
    }

    fun refreshSubAgents(serverId: String, threadId: String) {
        subAgentMonitors[ConversationKey(serverId, threadId)]?.forEach(SubAgentMonitor::refresh)
    }

    fun refreshRuntimeQueue(serverId: String, threadId: String) {
        requestRuntimeQueueRefresh(ConversationKey(serverId, threadId))
    }

    suspend fun openConversation(serverId: String, threadId: String): StateFlow<ConversationState> {
        val key = ConversationKey(serverId, threadId)
        val conversation = conversationLocks.withLock(key) {
            conversationLeases.acquire(key)
            try {
                val existing = conversations[key]
                if (existing != null) {
                    refreshConversation(key, existing)
                    existing
                } else {
                    val profile = awaitServer(serverId)
                    val created = MutableStateFlow(
                        ConversationState(
                            serverId = profile.id,
                            serverName = profile.name,
                            threadId = threadId,
                            title = "正在加载会话",
                            cwd = "",
                        ),
                    )
                    conversations[key] = created
                    try {
                        refreshConversation(key, created, failOnError = true)
                        created
                    } catch (error: Throwable) {
                        conversations.remove(key, created)
                        throw error
                    }
                }
            } catch (error: Throwable) {
                conversationLeases.release(key)
                throw error
            }
        }
        if (!conversation.value.isViewOnly && !conversation.value.needsSync) {
            serverStore.tasks.watch(serverId, threadId, conversation.value.activeTurnId)
        }
        requestRuntimeQueueRefresh(key)
        return conversation
    }

    suspend fun retryWriter(serverId: String, threadId: String) {
        val key = ConversationKey(serverId, threadId)
        conversationLocks.withLock(key) {
            val state = requireConversation(serverId, threadId)
            if (state.value.lockedSnapshotAt != null || state.value.needsSync) {
                refreshConversation(key, state)
                if (state.value.lockedSnapshotAt == null) requestRuntimeQueueRefresh(key)
            }
        }
    }

    suspend fun loadOlderConversationTurns(serverId: String, threadId: String): Boolean {
        val key = ConversationKey(serverId, threadId)
        val state = requireConversation(serverId, threadId)
        val pagingMutex = historyPagingMutexes.computeIfAbsent(key) { Mutex() }
        return pagingMutex.withLock {
            val cursor = state.value.history.olderTurnsCursor ?: return@withLock false
            state.updateState { current ->
                current.copy(
                    history = current.history.copy(
                        isLoadingOlderTurns = true,
                        olderTurnsError = null,
                    ),
                )
            }
            try {
                val api = api(serverId)
                val page = ProtocolMapper.threadTurnPage(api.listThreadTurns(threadId, cursor))
                if (page.nextCursor != null && page.nextCursor == cursor) {
                    throw ProtocolException("thread/turns/list 返回了未推进的游标")
                }
                val olderPageTurns = page.data.asReversed()
                var inserted = false
                state.updateState { current ->
                    if (current.history.olderTurnsCursor != cursor) return@updateState current
                    val loadedTurnIds = current.history.turns.mapTo(mutableSetOf(), ConversationTurn::id)
                    val olderTurns = olderPageTurns.filter { it.id !in loadedTurnIds }
                    inserted = olderTurns.isNotEmpty()
                    current.copy(
                        history = current.history.copy(
                            turns = olderTurns + current.history.turns,
                            olderTurnsCursor = page.nextCursor,
                            isLoadingOlderTurns = false,
                            olderTurnsError = null,
                        ),
                    )
                }
                inserted
            } catch (error: CancellationException) {
                state.updateState { current ->
                    current.copy(
                        history = current.history.copy(isLoadingOlderTurns = false),
                    )
                }
                throw error
            } catch (error: Throwable) {
                state.updateState { current ->
                    if (current.history.olderTurnsCursor != cursor) {
                        current
                    } else {
                        current.copy(
                            history = current.history.copy(
                                isLoadingOlderTurns = false,
                                olderTurnsError = error.toUserFacingError("无法加载更早内容"),
                            ),
                        )
                    }
                }
                false
            }
        }
    }

    internal fun receiptPending(serverId: String, threadId: String) = receiptDelivery.pending(serverId, threadId)

    private val outboxes = ConcurrentHashMap<ConversationKey, DesktopOutbox>()
    internal fun desktopOutbox(serverId: String, threadId: String): DesktopOutbox =
        outboxes.computeIfAbsent(ConversationKey(serverId, threadId)) {
            val key = "outbox:$threadId"
            DesktopOutbox(
                applicationScope,
                load = { cache.readOutbox(serverId, key) },
                save = { cache.write(serverId, key, it) },
                open = {
                    connections.connection(serverId, true)
                    openConversation(serverId, threadId)
                },
                release = { releaseConversation(serverId, threadId) },
                request = { message, send ->
                    val connection = connections.connection(serverId, false).connection
                    connection.desktopRequest(threadId, message, send)
                },
            )
        }

    internal suspend fun desktopControl(serverId: String, threadId: String, key: String, text: String?): String {
        val connection = connections.connection(serverId, false).connection
        return connection.request("desktop/control", buildJsonObject {
            put("threadId", threadId)
            put("key", key)
            put("action", if (text == null) "stop" else "steer")
            if (text != null) put("text", text)
        }, timeoutMillis = 55_000L).jsonObject.requiredString("status")
    }

    internal suspend fun desktopInspect(serverId: String, threadId: String, section: String, query: String): List<JsonObject> {
        val connection = connections.connection(serverId, false).connection
        return connection.request("desktop/inspect", buildJsonObject {
            put("threadId", threadId)
            put("section", section)
            put("query", query)
        }).jsonObject.requiredArray("data").map { it.jsonObject }
    }

    internal suspend fun fileApi(serverId: String, threadId: String): AppServerApi {
        val connection = connections.connection(serverId, false).connection
        return AppServerApi(connection, threadId.takeIf { connection.capabilities?.desktopFiles == true })
    }

    internal suspend fun desktopSuggestions(
        serverId: String, threadId: String, trigger: Char, query: String,
    ): List<String> {
        val method = when (trigger) {
            '@' -> "input/paths"
            '/' -> "input/slashSkills"
            else -> return emptyList()
        }
        val connection = connections.connection(serverId, false).connection
        return connection.request(method, buildJsonObject {
            put("threadId", threadId)
            put("query", query)
        }).jsonObject.requiredArray("data").map { it.jsonObject.requiredString("name") }
    }

    internal suspend fun submitWithReceipt(
        serverId: String, threadId: String, revision: String?, text: String, checkOnly: Boolean,
        onDelivered: suspend () -> Unit,
    ) {
        val key = ConversationKey(serverId, threadId)
        val state = requireConversation(serverId, threadId)
        val connection = connections.connection(serverId, false).connection
        require(connection.capabilities?.receipts == true && (checkOnly || connection.capabilities?.submit == true)) {
            "当前引擎不可续聊"
        }
        if (!checkOnly) {
            val current = state.value
            require(!current.needsSync && !current.isViewOnly && !current.isRunning &&
                current.activeTurnId == null && current.inputRevision == revision) { "会话已变化，请核对后再发送" }
        }
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                receiptDelivery.submit(serverId, threadId, revision, text, checkOnly, onDelivered, connection::receiptRequest)
            }
        } finally {
            conversationLocks.withLock(key) {
                if (conversations[key] === state && connection.status.value is ConnectionStatus.Connected) {
                    refreshConversation(key, state, restoring = connection)
                }
            }
        }
    }

    /** True for a new turn, false for steering. Only a new turn consumes composer options. */
    suspend fun sendMessage(
        serverId: String,
        threadId: String,
        input: List<UserInputPart>,
        options: TurnOptions = TurnOptions(),
        onDelivered: suspend () -> Unit = {},
    ): Boolean {
        require(awaitServer(serverId).engine.capabilities.runtimeTools) { "此引擎不支持运行时消息" }
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        require(input.isNotEmpty()) { "消息内容不能为空" }
        val text = input.filterIsInstance<UserInputPart.Text>().joinToString("\n") { it.text }.trim()
        require(text.isNotEmpty() || input.any { it !is UserInputPart.Text }) { "消息内容不能为空" }
        val state = requireConversation(serverId, threadId)
        val activeTurnId = state.value.activeTurnId
        var newTurn = activeTurnId == null
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            delivery.submit(
                key = deliveryKey(serverId, threadId, input),
                title = state.value.serverName + " · " + state.value.title,
                turnId = activeTurnId,
                onDelivered = onDelivered,
                received = { ticket ->
                    newTurn = ticket.turnId == null
                    state.value.items.containsClientMessage(ticket.clientId) ||
                        if (ticket.turnId != null) {
                            loadAllTurnItems(api(serverId), threadId, ticket.turnId).containsClientMessage(ticket.clientId)
                        } else {
                            findReceipt(ticket.clientId) { cursor ->
                                ProtocolMapper.threadTurnPage(api(serverId).listThreadTurns(threadId, cursor))
                            }
                        }
                },
            ) { clientId ->
                require(requireConversation(serverId, threadId) === state &&
                    state.value.activeTurnId == activeTurnId && !state.value.isViewOnly && !state.value.needsSync &&
                    connectionStatuses.value[serverId] is ConnectionStatus.Connected) {
                    "会话状态已变化，请刷新后确认"
                }
                submitMessage(serverId, threadId, input, options, state, activeTurnId, clientId)
            }
        }
        return newTurn
    }

    private suspend fun submitMessage(
        serverId: String,
        threadId: String,
        input: List<UserInputPart>,
        options: TurnOptions,
        state: MutableStateFlow<ConversationState>,
        activeTurnId: String?,
        clientId: String,
    ) {
        if (activeTurnId == null) {
            val messageTitle = input.conversationTitle()
            state.updateState { current ->
                current.copy(
                    title = if (current.title == "新会话") messageTitle.take(72) else current.title,
                    isRunning = true,
                    errorMessage = null,
                )
            }
            setThreadAttention(serverId, threadId, ThreadAttention.RUNNING)
        } else {
            state.updateState { it.copy(errorMessage = null) }
        }

        try {
            if (activeTurnId != null) {
                // Steering acknowledges input to an existing turn. Only its events change runtime state.
                api(serverId).steerTurn(threadId, activeTurnId, clientId, input)
                return
            }
            val result = api(serverId).startTurn(threadId, clientId, input, options)
            val turnId = result.requiredObject("turn").requiredString("id")
            state.updateState { current ->
                if (current.activeTurnId != null && current.activeTurnId != turnId) current
                else current.reduceConversationEvent(ConversationEvent.TurnStarted(turnId)).afterAcceptedOptions(options)
            }
            if (state.value.activeTurnId == turnId) serverStore.tasks.watch(serverId, threadId, turnId)
        } catch (error: Throwable) {
            state.updateState { current ->
                current.afterSubmissionFailure(activeTurnId, error.toUserFacingError("发送消息失败"))
            }
            if (activeTurnId == null && state.value.activeTurnId == null) {
                setThreadAttention(serverId, threadId, ThreadAttention.FAILED)
            }
            throw error
        }
    }

    suspend fun queueInput(serverId: String, threadId: String, input: List<UserInputPart>, onDelivered: suspend () -> Unit) {
        require(input.isNotEmpty()) { "消息内容不能为空" }
        val state = requireConversation(serverId, threadId)
        val conversation = state.value
        conversation.checkWriterAvailable()
        check(!conversation.isViewOnly) { "此会话当前仅可查看" }
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                delivery.submit(
                    key = "queue-" + deliveryKey(serverId, threadId, input),
                    title = conversation.serverName + " · " + conversation.title,
                    turnId = conversation.activeTurnId,
                    onDelivered = onDelivered,
                    received = { ticket ->
                        val target = api(serverId)
                        state.value.items.containsClientMessage(ticket.clientId) ||
                            target.hasQueuedMessage(threadId, ticket.clientId) ||
                            findReceipt(ticket.clientId) { cursor ->
                                ProtocolMapper.threadTurnPage(target.listThreadTurns(threadId, cursor))
                            }
                    },
                ) { clientId ->
                    require(requireConversation(serverId, threadId) === state && !state.value.isViewOnly &&
                        !state.value.needsSync && state.value.activeTurnId == conversation.activeTurnId &&
                        connectionStatuses.value[serverId] is ConnectionStatus.Connected) { "会话已变化，请核对后再排队" }
                    api(serverId).queueInput(threadId, clientId, input)
                }
            }
        } finally {
            requestRuntimeQueueRefresh(ConversationKey(serverId, threadId))
        }
    }

    suspend fun deleteQueuedInput(serverId: String, threadId: String, entryId: String): Boolean {
        val state = requireConversation(serverId, threadId)
        state.value.checkWriterAvailable()
        check(!state.value.isViewOnly) { "此会话当前仅可查看" }
        try {
            val deleted = api(serverId).deleteQueuedInput(threadId, entryId)
            if (deleted) state.updateState { current ->
                current.copy(runtimeStatus = current.runtimeStatus.copy(
                    queue = current.runtimeStatus.queue?.let { queue ->
                        queue.copy(entries = queue.entries.filterNot { it.id == entryId })
                    },
                ))
            }
            return deleted
        } finally {
            requestRuntimeQueueRefresh(ConversationKey(serverId, threadId))
        }
    }

    suspend fun sendMessage(serverId: String, threadId: String, message: String) =
        sendMessage(serverId, threadId, listOf(UserInputPart.Text(message)))

    suspend fun runShellCommand(serverId: String, threadId: String, command: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        val normalized = command.trim()
        require(normalized.isNotEmpty()) { "Shell 命令不能为空" }
        val state = requireConversation(serverId, threadId)
        require(!state.value.isRunning) { "当前任务结束后才能执行 Shell 命令" }
        state.updateState { current -> current.copy(isRunning = true, errorMessage = null) }
        setThreadAttention(serverId, threadId, ThreadAttention.RUNNING)
        try {
            api(serverId).runShellCommand(threadId, normalized)
        } catch (error: Throwable) {
            state.updateState { current ->
                if (current.activeTurnId == null) {
                    current.copy(
                        isRunning = false,
                        errorMessage = error.toUserFacingError("执行 Shell 命令失败"),
                    )
                } else {
                    current
                }
            }
            setThreadAttention(serverId, threadId, ThreadAttention.FAILED)
            throw error
        }
    }

    suspend fun terminateBackgroundTerminal(serverId: String, threadId: String, processId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        require(processId.isNotBlank()) { "后台命令进程 ID 不能为空" }
        check(api(serverId).terminateBackgroundTerminal(threadId, processId)) {
            "命令已经结束或无法终止"
        }
        val key = ConversationKey(serverId, threadId)
        applyBackgroundTerminalChange(key, BackgroundTerminalChange.Remove(processId = processId))
        releaseConversationIfUnused(key)
    }

    suspend fun interrupt(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        val state = requireConversation(serverId, threadId)
        val turnId = state.value.activeTurnId ?: return
        api(serverId).interruptTurn(threadId, turnId)
    }

    suspend fun forkConversation(serverId: String, threadId: String, lastTurnId: String? = null): String {
        val snapshot = ProtocolMapper.threadMetadata(api(serverId).forkThread(threadId, lastTurnId))
        conversations[ConversationKey(serverId, snapshot.summary.id)] =
            MutableStateFlow(snapshot.toConversationState(awaitServer(serverId)))
        bumpThreadRevision(serverId)
        return snapshot.summary.id
    }

    suspend fun renameConversation(serverId: String, threadId: String, name: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        val normalized = name.trim()
        require(normalized.isNotEmpty()) { "会话名称不能为空" }
        api(serverId).request(
            StableRpcMethod.THREAD_NAME_SET,
            buildJsonObject {
                put("threadId", threadId)
                put("name", normalized)
            },
        )
        conversations[ConversationKey(serverId, threadId)]?.updateState { it.copy(title = normalized) }
        bumpThreadRevision(serverId)
    }

    suspend fun archiveConversation(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        api(serverId).request(
            StableRpcMethod.THREAD_ARCHIVE,
            buildJsonObject { put("threadId", threadId) },
        )
        if (tasks.lastThread(serverId) == threadId) tasks.rememberThread(serverId, null)
        tasks.pin(serverId, tasks.pinned(serverId) - threadId)
        cache.remove(serverId, threadId)
        val key = ConversationKey(serverId, threadId)
        conversations.remove(key)
        removePendingItemUpdates(key)
        conversationEventBuffers.remove(key)
        terminals.buffers.remove(key)
        historyPagingMutexes.remove(key)
        bumpThreadRevision(serverId)
    }

    suspend fun unarchiveConversation(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        api(serverId).request(
            StableRpcMethod.THREAD_UNARCHIVE,
            buildJsonObject { put("threadId", threadId) },
        )
        bumpThreadRevision(serverId)
    }

    suspend fun deleteConversation(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        api(serverId).request(
            StableRpcMethod.THREAD_DELETE,
            buildJsonObject { put("threadId", threadId) },
        )
        permissionStore.clearThread(serverId, threadId)
        setThreadAttention(serverId, threadId, null)
        serverStore.tasks.forget(serverId, threadId)
        cache.remove(serverId, threadId)
        val key = ConversationKey(serverId, threadId)
        conversations.remove(key)
        removePendingItemUpdates(key)
        conversationEventBuffers.remove(key)
        terminals.buffers.remove(key)
        historyPagingMutexes.remove(key)
        removePendingRequests(serverId, threadId)
        bumpThreadRevision(serverId)
    }

    suspend fun compactConversation(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        api(serverId).request(
            StableRpcMethod.THREAD_COMPACT,
            buildJsonObject { put("threadId", threadId) },
        )
    }

    suspend fun getRemoteFileMetadata(serverId: String, path: String): RemoteFileMetadata =
        api(serverId).getFileMetadata(path)

    suspend fun readRemoteFilePreview(serverId: String, path: String): ByteArray =
        api(serverId).readFilePreview(path)

    suspend fun downloadRemoteFile(serverId: String, path: String, output: OutputStream): Long =
        api(serverId).downloadFile(path, output)

    suspend fun reviewConversation(
        serverId: String,
        threadId: String,
        target: ReviewTarget,
        delivery: ReviewDelivery,
    ): String {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        val response = api(serverId).review(threadId, target, delivery)
        return response.requiredString("reviewThreadId")
    }

    suspend fun getGoal(serverId: String, threadId: String): ThreadGoal? {
        if (!awaitServer(serverId).engine.capabilities.runtimeTools) return null
        val targetApi = api(serverId)
        val key = ConversationKey(serverId, threadId)
        val revisions = goalRevisions.computeIfAbsent(key) { AtomicLong() }
        val revision = revisions.incrementAndGet()
        val response = targetApi.request(
            StableRpcMethod.THREAD_GOAL_GET,
            buildJsonObject { put("threadId", threadId) },
        ).jsonObject
        val goal = (response["goal"] as? JsonObject)?.let(ProtocolMapper::threadGoal)
        applyGoalResponse(key, revisions, revision, goal)
        return if (revisions.get() == revision) goal else conversations[key]?.value?.goal
    }

    suspend fun setGoal(
        serverId: String,
        threadId: String,
        objective: String,
        status: ThreadGoalStatus = ThreadGoalStatus.ACTIVE,
        tokenBudget: Long? = null,
    ): ThreadGoal {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        require(objective.isNotBlank()) { "目标不能为空" }
        val targetApi = api(serverId)
        val key = ConversationKey(serverId, threadId)
        val revisions = goalRevisions.computeIfAbsent(key) { AtomicLong() }
        val revision = revisions.incrementAndGet()
        val response = targetApi.request(
            StableRpcMethod.THREAD_GOAL_SET,
            buildJsonObject {
                put("threadId", threadId)
                put("objective", objective.trim())
                put("status", status.wireValue)
                put("tokenBudget", tokenBudget?.let(::JsonPrimitive) ?: JsonNull)
            },
        ).jsonObject
        return ProtocolMapper.threadGoal(response.requiredObject("goal")).also { goal ->
            applyGoalResponse(key, revisions, revision, goal)
        }
    }

    suspend fun clearGoal(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        val targetApi = api(serverId)
        val key = ConversationKey(serverId, threadId)
        val revisions = goalRevisions.computeIfAbsent(key) { AtomicLong() }
        val revision = revisions.incrementAndGet()
        targetApi.request(
            StableRpcMethod.THREAD_GOAL_CLEAR,
            buildJsonObject { put("threadId", threadId) },
        )
        applyGoalResponse(key, revisions, revision, null)
    }

    private fun applyGoalResponse(key: ConversationKey, revisions: AtomicLong, revision: Long, goal: ThreadGoal?) {
        conversations[key]?.updateState { current ->
            if (revisions.get() != revision) current else current.copy(
                goal = goal,
                goalLoaded = true,
                runtimeStatus = current.runtimeStatus.reduce(RuntimeStatusEvent.GoalSynced),
            )
        }
    }

    fun releaseConversation(serverId: String, threadId: String) {
        val key = ConversationKey(serverId, threadId)
        applicationScope.launch {
            conversationLocks.withLock(key) {
                conversationLeases.release(key)
                releaseConversationIfUnusedLocked(key)
            }
        }
    }

    private fun releaseConversationIfUnused(key: ConversationKey) {
        applicationScope.launch {
            conversationLocks.withLock(key) {
                releaseConversationIfUnusedLocked(key)
            }
        }
    }

    private suspend fun releaseConversationIfUnusedLocked(key: ConversationKey) {
        if (conversationLeases.isHeld(key)) return
        val conversation = conversations[key] ?: return
        if (conversation.value.requiresRuntimeRetention) return
        if (conversation.value.lockedSnapshotAt == null) runSuspendCatching {
            api(key.serverId).request(
                StableRpcMethod.THREAD_UNSUBSCRIBE,
                buildJsonObject { put("threadId", key.threadId) },
            )
        }
        conversations.remove(key, conversation)
        pendingResumeGoalSnapshots.remove(key)
        removePendingItemUpdates(key)
        conversationEventBuffers.remove(key)
        terminals.buffers.remove(key)
        historyPagingMutexes.remove(key)
        runtimeQueueRefreshes.remove(key)?.revision?.incrementAndGet()
        goalRevisions.remove(key)?.incrementAndGet()
        removePendingRequests(key.serverId, key.threadId)
    }

    fun clearConversationError(serverId: String, threadId: String) {
        conversations[ConversationKey(serverId, threadId)]?.updateState { it.copy(errorMessage = null) }
    }

    fun respondToApproval(
        serverId: String,
        threadId: String,
        requestKey: String,
        decision: ApprovalChoice,
    ) {
        val request = requireConversation(serverId, threadId).value.pendingRequests
            .singleOrNull { it.requestKey == requestKey } as? PendingServerRequest.Approval
            ?: error("审批请求已失效")
        require(decision in request.decisions) { "该审批选项不可用" }
        val audit = when (decision) {
            ApprovalDecision.ACCEPT -> "允许一次"
            ApprovalDecision.ACCEPT_FOR_SESSION -> "本会话允许"
            ApprovalDecision.DECLINE -> "拒绝"
            ApprovalDecision.CANCEL -> "拒绝并中断"
            is ExecPolicyAmendment -> "提交命令规则并允许本次操作"
            is NetworkPolicyAmendment ->
                if (decision.action == NetworkPolicyRuleAction.ALLOW) "提交允许访问规则" else "提交阻止访问规则"
        }
        respondToServerRequest(serverId, threadId, requestKey, approvalResponse(decision), audit)
    }

    fun respondToQuestions(
        serverId: String,
        threadId: String,
        requestKey: String,
        answers: Map<String, List<String>>,
    ) = respondToServerRequest(
        serverId,
        threadId,
        requestKey,
        buildJsonObject {
            put(
                "answers",
                buildJsonObject {
                    answers.forEach { (questionId, values) ->
                        put(
                            questionId,
                            buildJsonObject {
                                put("answers", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
                            },
                        )
                    }
                },
            )
        },
    )

    fun respondToMcpElicitation(
        serverId: String,
        threadId: String,
        requestKey: String,
        action: String,
        content: JsonElement? = null,
    ) = respondToServerRequest(
        serverId,
        threadId,
        requestKey,
        buildJsonObject {
            put("action", action)
            put("content", content ?: JsonNull)
            put("_meta", JsonNull)
        },
    )

    fun respondToPermissions(
        serverId: String,
        threadId: String,
        requestKey: String,
        permissions: JsonObject,
        sessionScope: Boolean,
        strictAutoReview: Boolean,
    ) = respondToServerRequest(
        serverId,
        threadId,
        requestKey,
        buildJsonObject {
            require(!sessionScope || !strictAutoReview) {
                "严格自动审查只支持当前回合"
            }
            put("permissions", permissions)
            put("scope", if (sessionScope) "session" else "turn")
            if (strictAutoReview) put("strictAutoReview", true)
        },
        audit = when {
            permissions.isEmpty() -> "拒绝权限请求"
            sessionScope -> "授权本会话"
            strictAutoReview -> "授权本回合 · 严格审查"
            else -> "授权本回合"
        },
    )

    suspend fun models(serverId: String): List<ModelOption> =
        if (awaitServer(serverId).engine.capabilities.modelSelection) StableFeatureApi(api(serverId)).models() else emptyList()

    suspend fun modelProviderCapabilities(serverId: String): FeatureActionResult =
        StableFeatureApi(api(serverId)).modelProviderCapabilities()

    internal suspend fun searchProject(serverId: String, cwd: String, query: String): List<String> {
        if (servers.value.find { it.id == serverId }?.engine?.capabilities?.files != true) return emptyList()
        return StableFeatureApi(api(serverId)).searchProject(cwd, query)
    }

    internal suspend fun inputResources(
        serverId: String, trigger: Char, cwd: String?, threadId: String? = null,
    ): InputResourceLoadResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val caps = servers.value.find { it.id == serverId }?.engine?.capabilities ?: return@withContext InputResourceLoadResult()
        StableFeatureApi(api(serverId)).inputResources(trigger, cwd, threadId, caps)
    }

    suspend fun featureCatalog(
        serverId: String,
        area: FeatureArea,
        cwd: String? = null,
        threadId: String? = null,
        forceRefresh: Boolean = false,
    ): FeatureCatalog = StableFeatureApi(api(serverId)).catalog(area, cwd, threadId, forceRefresh)

    suspend fun executeFeatureAction(serverId: String, action: FeatureAction): FeatureActionResult =
        StableFeatureApi(api(serverId)).execute(action)

    suspend fun account(serverId: String): AccountOverview = StableFeatureApi(api(serverId)).account()

    internal suspend fun desktopQuota(serverId: String, force: Boolean): DesktopQuota {
        val connection = connections.connection(serverId, false).connection
        val response = connection.request("desktop/quota", buildJsonObject { put("force", force) })
        return AccountFeatureMapper.desktopQuota(response.jsonObject)
    }

    suspend fun rateLimits(serverId: String): AccountRateLimits? =
        if (awaitServer(serverId).engine.capabilities.account) StableFeatureApi(api(serverId)).rateLimits() else null

    suspend fun accountUsage(serverId: String): AccountUsage? =
        if (awaitServer(serverId).engine.capabilities.account) StableFeatureApi(api(serverId)).accountUsage() else null

    suspend fun loginWithApiKey(serverId: String, apiKey: String): LoginChallenge =
        StableFeatureApi(api(serverId)).loginWithApiKey(apiKey)

    suspend fun loginWithChatGpt(serverId: String, deviceCode: Boolean): LoginChallenge =
        StableFeatureApi(api(serverId)).loginWithChatGpt(deviceCode)

    suspend fun cancelLogin(serverId: String, loginId: String) =
        StableFeatureApi(api(serverId)).cancelLogin(loginId)

    suspend fun logout(serverId: String) = StableFeatureApi(api(serverId)).logout()

    suspend fun consumeRateLimitReset(serverId: String, creditId: String?): FeatureActionResult =
        StableFeatureApi(api(serverId)).consumeRateLimitReset(creditId)

    suspend fun sendCreditsNudge(serverId: String, creditType: String): FeatureActionResult =
        StableFeatureApi(api(serverId)).sendCreditsNudge(creditType)

    suspend fun configuration(serverId: String, cwd: String?): ServerConfiguration =
        StableFeatureApi(api(serverId)).configuration(cwd)

    private suspend fun api(
        serverId: String,
        retryFailed: Boolean = false,
    ): AppServerApi = AppServerApi(connections.connection(serverId, retryFailed).connection)

    private suspend fun establishConnection(serverId: String): ManagedConnection {
        val cached = awaitServer(serverId)
        profiles.discover(cached.gateway)
        val server = serverStore.settings.first().servers.singleOrNull { it.id == serverId && it.engine.available }
            ?: error("服务器未提供该引擎或引擎离线")
        val restored = serverStore.tasks.unread(serverId).mapValues { (_, attention) ->
            ThreadAttentionState(attention, threadAttentionRevision.incrementAndGet())
        }
        if (restored.isNotEmpty()) mutableThreadAttention.update { all ->
            all + (serverId to (restored + all[serverId].orEmpty()))
        }
        return ManagedConnection(profiles.open(server))
    }

    private suspend fun reconnectProxyServers(proxyId: String) {
        val settings = serverStore.settings.first()
        val referenced = settings.servers.filter { it.proxyId == proxyId }
        val reconnectIds = referenced.mapNotNull { server ->
            val status = mutableConnectionStatuses.value[server.id]
            server.id.takeIf {
                server.id == settings.activeServerId || status is ConnectionStatus.Connected || status is ConnectionStatus.Connecting
            }
        }
        referenced.forEach { server ->
            connections.close(server.id)
            clearConnectionState(server.id)
        }
        reconnectIds.forEach { serverId ->
            applicationScope.launch { runSuspendCatching { connect(serverId) } }
        }
    }

    private fun closeManagedConnection(managed: ManagedConnection) {
        managed.observers.forEach(Job::cancel)
        managed.connection.close()
    }

    private fun clearConnectionState(serverId: String) {
        asyncQuestionNotifications.clearServer(serverId)
        goalRevisions.filterKeys { it.serverId == serverId }.values.forEach { it.incrementAndGet() }
        pendingResumeGoalSnapshots.removeIf { it.serverId == serverId }
        clearServerPendingRequests(serverId)
        conversations.entries.filter { it.key.serverId == serverId }.forEach { (key, state) ->
            runtimeQueueRefreshes[key]?.revision?.incrementAndGet()
            state.updateState { it.copy(runtimeStatus = it.runtimeStatus.markStale()) }
        }
    }

    private fun observeConnection(
        serverId: String,
        managed: ManagedConnection,
    ): List<Job> {
        val connection = managed.connection
        // An open already waiting for this connection will perform its own refresh.
        val retained = conversations.entries.filter { (key, _) ->
            key.serverId == serverId && !conversationEventBuffers.containsKey(key)
        }
        retained.forEach { (_, state) ->
            state.updateState { it.copy(needsSync = true) }
        }
        val statusObserver = applicationScope.launch {
            connection.status.collect { status ->
                if (connections.isCurrent(serverId, managed)) {
                    mutableConnectionStatuses.updateValue(serverId, status)
                    conversations.entries.filter { it.key.serverId == serverId }.forEach { (key, state) ->
                        if (status is ConnectionStatus.Connected) {
                            requestRuntimeQueueRefresh(key)
                        } else {
                            goalRevisions[key]?.incrementAndGet()
                            runtimeQueueRefreshes[key]?.revision?.incrementAndGet()
                            state.updateState { it.copy(runtimeStatus = it.runtimeStatus.markStale()) }
                        }
                    }
                }
            }
        }
        val eventObserver = applicationScope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.events.collect { event ->
                if (!connections.isCurrent(serverId, managed)) return@collect
                try {
                    if (connection.capabilities?.watch == true && event is ServerEvent.Notification && event.method == "thread/changed") {
                        val key = ConversationKey(serverId, event.params.requiredString("threadId"))
                        conversationLocks.withLock(key) {
                            if (connections.isCurrent(serverId, managed)) {
                                conversations[key]?.let { state ->
                                    when (val status = event.params.optionalString("state")) {
                                        "missing", "unavailable" -> state.updateState {
                                            it.copy(
                                                needsSync = true, canAcceptDirectInput = false, inputRevision = null,
                                                isRunning = status != "missing" && it.isRunning,
                                                activeTurnId = it.activeTurnId.takeUnless { status == "missing" },
                                                errorMessage = UserFacingError(
                                                    if (status == "missing") "桌面会话已移除，请刷新列表"
                                                    else "桌面会话暂时无法读取，正在等待恢复",
                                                ),
                                            )
                                        }
                                        else -> refreshConversation(key, state, restoring = connection)
                                    }
                                }
                                releaseConversationIfUnusedLocked(key)
                            }
                        }
                        bumpThreadRevision(serverId)
                    } else {
                        handleServerEvent(serverId, connection, event)
                    }
                } catch (error: Throwable) {
                    val threadId = event.paramsOrNull()?.optionalString("threadId")
                    if (threadId != null) {
                        conversations[ConversationKey(serverId, threadId)]?.updateState {
                            it.copy(errorMessage = error.toUserFacingError("处理服务器事件失败"))
                        }
                    }
                } finally {
                    if (connection.status.value !is ConnectionStatus.Connected) {
                        val threadId = event.paramsOrNull()?.optionalString("threadId")
                        if (threadId != null) {
                            conversations[ConversationKey(serverId, threadId)]?.updateState {
                                it.copy(runtimeStatus = it.runtimeStatus.markStale())
                            }
                        }
                    }
                }
            }
        }
        // Subscribe before thread/resume can generate a burst of streaming events.
        // Only the thread being refreshed buffers deltas until its snapshot is installed.
        val restore = applicationScope.launch {
            val diagnostics = connection.diagnostics
            diagnostics.setPhase("restore")
            diagnostics.restoreTotal = retained.size
            for ((key, state) in retained.sortedByDescending { conversationLeases.isHeld(it.key) }) {
                conversationLocks.withLock(key) {
                    if (conversations[key] === state && connections.isCurrent(serverId, managed)) {
                        refreshConversation(key, state, restoring = connection)
                    }
                }
                diagnostics.restoreCompleted += 1
            }
            diagnostics.setPhase("ready")
            if (connections.isCurrent(serverId, managed)) bumpThreadRevision(serverId)
        }
        return listOf(statusObserver, eventObserver, restore)
    }

    private fun handleServerEvent(
        serverId: String,
        connection: AppServerConnection,
        event: ServerEvent,
    ) {
        when (event) {
            is ServerEvent.Request -> handleServerRequest(serverId, connection, event)
            is ServerEvent.Notification -> handleNotification(serverId, event.method, event.params)
        }
    }

    private fun handleServerRequest(
        serverId: String,
        connection: AppServerConnection,
        request: ServerEvent.Request,
    ) {
        if (request.method !in SUPPORTED_SERVER_REQUESTS) {
            connection.respondError(request.id, METHOD_NOT_FOUND, "客户端不支持服务端请求：${request.method}")
            return
        }
        val threadId = request.params.requiredString("threadId")
        val conversation = conversations[ConversationKey(serverId, threadId)]
        if (conversation == null) {
            connection.respondError(request.id, INVALID_REQUEST, "会话尚未在客户端打开")
            return
        }
        val requestKey = requestKey(serverId, request.id)
        val pending = ProtocolMapper.pendingServerRequest(
            method = request.method,
            params = request.params,
            requestKey = requestKey,
            receivedAtMillis = System.currentTimeMillis(),
        )
        pendingRequestRoutes[requestKey] = PendingRequestRoute(request.id, threadId, pending.turnId)
        conversation.updateState { current ->
            current.copy(pendingRequests = current.pendingRequests.filterNot { it.requestKey == requestKey } + pending)
        }
        setThreadAttention(serverId, threadId, ThreadAttention.NEEDS_INPUT)
        notifyConversation(
            ConversationNotification(
                serverId = serverId,
                threadId = threadId,
                title = conversation.value.title,
                message = pending.notificationMessage(),
                attention = ThreadAttention.NEEDS_INPUT,
                approval = pending is PendingServerRequest.Approval || pending is PendingServerRequest.Permissions,
            ),
        )
    }

    private fun handleNotification(serverId: String, method: String, params: JsonObject) {
        ProtocolMapper.subAgentEvent(method, params)?.let { event ->
            subAgentMonitors.entries.filter { it.key.serverId == serverId }
                .forEach { (_, monitors) -> monitors.forEach { it.accept(event) } }
        }
        val notification = ProtocolMapper.notification(serverId, method, params)
        if (notification.bumpFeatureRevision) bumpFeatureRevision(serverId)
        if (notification.bumpRateLimitRevision) bumpRateLimitRevision(serverId)
        if (notification.bumpThreadRevision) bumpThreadRevision(serverId)
        notification.serverNotice?.let { addServerNotice(serverId, it) }

        val threadId = notification.threadId ?: return
        val key = ConversationKey(serverId, threadId)
        if (notification.conversationEvent is ConversationEvent.GoalChanged) {
            goalRevisions.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
        }
        RuntimeStatusMapper.notification(method, params)?.let { runtimeEvent ->
            conversations[key]?.updateState { it.copy(runtimeStatus = it.runtimeStatus.reduce(runtimeEvent)) }
            if (runtimeEvent == RuntimeStatusEvent.QueueChanged) requestRuntimeQueueRefresh(key)
        }
        val event = notification.conversationEvent ?: return
        conversations[key]?.value?.let { conversation ->
            if (asyncQuestionNotifications.accept(serverId, threadId, method, event)) {
                notifyConversation(
                    ConversationNotification(
                        serverId = serverId,
                        threadId = threadId,
                        title = conversation.title,
                        message = "Codex 有新的问题，可以打开会话回复",
                        attention = ThreadAttention.NEEDS_INPUT,
                    ),
                )
            }
        }
        event.backgroundTerminalChange()?.let { change ->
            terminals.buffers[key]?.let { buffer ->
                synchronized(buffer) {
                    if (buffer.accepting) buffer.changes += change
                }
            }
            applyBackgroundTerminalChange(key, change)
        }
        if (tryBufferConversationEvent(key, event)) return
        applyConversationEvent(serverId, threadId, event)
        if (event is ConversationEvent.ItemUpserted && !event.isActive) {
            releaseConversationIfUnused(key)
        }
    }

    private fun applyConversationEvent(
        serverId: String,
        threadId: String,
        event: ConversationEvent,
    ) {
        val key = ConversationKey(serverId, threadId)
        val state = conversations[key]
        if (state?.value?.lockedSnapshotAt != null) return
        when (event) {
            is ConversationEvent.StatusChanged -> {
                state?.updateState { current ->
                    current.reduceConversationEvent(event)
                }
                when (event.status) {
                    ConversationRunStatus.ACTIVE ->
                        setThreadAttention(serverId, threadId, ThreadAttention.RUNNING)

                    ConversationRunStatus.SYSTEM_ERROR ->
                        setThreadAttention(serverId, threadId, ThreadAttention.FAILED)

                    ConversationRunStatus.INACTIVE -> Unit
                }
            }

            is ConversationEvent.Closed -> {
                removePendingRequests(serverId, threadId)
                state?.updateState { current ->
                    current.reduceConversationEvent(event)
                }
                pendingResumeGoalSnapshots.remove(key)
                removePendingItemUpdates(key)
                conversationEventBuffers.remove(key)
                terminals.buffers.remove(key)
                historyPagingMutexes.remove(key)
                runtimeQueueRefreshes.remove(key)?.revision?.incrementAndGet()
                goalRevisions.remove(key)?.incrementAndGet()
                conversations.remove(key)
            }

            is ConversationEvent.GoalChanged -> {
                val announce = !pendingResumeGoalSnapshots.remove(key)
                state?.updateState { current ->
                    current.reduceConversationEvent(event, announceGoal = announce)
                }
            }

            is ConversationEvent.TurnStarted -> {
                if (state == null) return
                state.updateState { current ->
                    current.reduceConversationEvent(event)
                }
                if (state.value.activeTurnId == event.turnId && state.value.pendingRequests.isEmpty()) {
                    serverStore.tasks.watch(serverId, threadId, event.turnId)
                    setThreadAttention(serverId, threadId, ThreadAttention.RUNNING)
                }
            }

            is ConversationEvent.TurnCompleted -> {
                if (state == null) return
                val before = state.value
                pendingRequestRoutes.entries.removeIf { (id, route) ->
                    id.startsWith("$serverId:") && route.threadId == threadId && route.turnId == event.turnId
                }
                removePendingItemUpdates(key, event.turnId)
                if (!before.isCurrentCompletion(event)) {
                    state.updateState { it.reduceConversationEvent(event) }
                    releaseConversationIfUnused(key)
                    return
                }
                if (serverStore.tasks.currentTurn(serverId, threadId) == event.turnId) {
                    serverStore.tasks.watch(serverId, threadId, null)
                }
                val completedTurnItems = before.items.filter { it.turnId == event.turnId }
                val shellItem = completedTurnItems.singleOrNull() as? ConversationItem.UserShellCommand
                val shellFailed = shellItem?.status == ActivityStatus.FAILED ||
                    shellItem?.status == ActivityStatus.DECLINED
                state.updateState { current ->
                    current.reduceConversationEvent(event)
                }
                val failed = event.status != ConversationTurnStatus.INTERRUPTED &&
                    (event.status == ConversationTurnStatus.FAILED || event.error != null || shellFailed)
                val completionAttention = if (!failed) {
                    ThreadAttention.READY
                } else {
                    ThreadAttention.FAILED
                }
                setThreadAttention(
                    serverId,
                    threadId,
                    if (state.value.pendingRequests.isNotEmpty()) ThreadAttention.NEEDS_INPUT
                    else if (event.status == ConversationTurnStatus.INTERRUPTED) null
                    else completedThreadAttention(
                        hasError = failed,
                        isViewed = false,
                    ),
                )
                if (state.value.parentThreadId == null) {
                    notifyConversation(
                        ConversationNotification(
                            serverId = serverId,
                            threadId = threadId,
                            title = state.value.title,
                            message = event.resultMessage(shellItem != null, shellFailed),
                            attention = completionAttention,
                        ),
                    )
                }
                releaseConversationIfUnused(key)
            }

            is ConversationEvent.ItemUpserted -> {
                if (state == null) return
                state.updateState { current ->
                    current.reduceConversationEvent(event)
                }
                val route = ItemRoute(serverId, threadId, event.item.turnId, event.item.id)
                if (event.isActive) replayPendingItemUpdates(state, route)
                else pendingItemUpdates.remove(route)
            }

            is ConversationEvent.ItemChanged -> {
                if (state == null) return
                val update = PendingItemUpdate(event.method, event.markActive, event.update)
                if (!state.updateItem(event.turnId, event.itemId, event.markActive, event.update::apply)) {
                    val route = ItemRoute(serverId, threadId, event.turnId, event.itemId)
                    var firstPendingUpdate = false
                    pendingItemUpdates.compute(route) { _, current ->
                        firstPendingUpdate = current == null
                        current.orEmpty().toMutableList().apply { add(update) }
                    }
                    if (firstPendingUpdate) {
                        val current = state.value
                        Log.w(
                            LOG_TAG,
                            "暂存缺少基础条目的流式事件：method=${event.method}, " +
                                "turnId=${event.turnId}, itemId=${event.itemId}, " +
                                "activeTurnId=${current.activeTurnId}, itemCount=${current.items.size}",
                        )
                    }
                }
            }

            is ConversationEvent.RequestResolved -> {
                pendingRequestRoutes.remove(event.requestKey)
                state?.updateState { current ->
                    current.reduceConversationEvent(event)
                }
                state?.value?.let { current ->
                    setThreadAttention(
                        serverId,
                        threadId,
                        if (current.pendingRequests.isNotEmpty()) ThreadAttention.NEEDS_INPUT
                        else if (current.isRunning) ThreadAttention.RUNNING else null,
                    )
                }
            }

            else -> state?.updateState { current ->
                current.reduceConversationEvent(event)
            }
        }
    }

    private fun removePendingRequests(serverId: String, threadId: String) {
        pendingRequestRoutes.entries
            .filter { (key, request) -> key.startsWith("$serverId:") && request.threadId == threadId }
            .forEach { pendingRequestRoutes.remove(it.key) }
        conversations[ConversationKey(serverId, threadId)]?.updateState { it.copy(pendingRequests = emptyList()) }
    }

    private fun clearServerPendingRequests(serverId: String) {
        pendingRequestRoutes.keys
            .filter { it.startsWith("$serverId:") }
            .forEach { pendingRequestRoutes.remove(it) }
        conversations.entries
            .filter { it.key.serverId == serverId }
            .forEach { it.value.updateState { state -> state.copy(pendingRequests = emptyList()) } }
        mutableThreadAttention.update { all ->
            val kept = all[serverId].orEmpty().filterValues {
                it.attention == ThreadAttention.READY || it.attention == ThreadAttention.FAILED
            }
            if (kept.isEmpty()) all - serverId else all + (serverId to kept)
        }
    }

    private fun requireConversation(serverId: String, threadId: String): MutableStateFlow<ConversationState> =
        conversations[ConversationKey(serverId, threadId)] ?: error("会话尚未打开")

    suspend fun loadConversationTurnDetails(serverId: String, threadId: String, turnId: String) {
        requireConversation(serverId, threadId).loadTurnDetails(turnId) {
            loadAllTurnItems(api(serverId), threadId, turnId)
        }
    }

    private suspend fun hydrateSnapshot(
        key: ConversationKey,
        api: AppServerApi,
        metadata: JsonObject,
        buffer: ConversationEventBuffer,
    ): ThreadSnapshot {
        return try {
            val snapshot = ProtocolMapper.resumedThreadSnapshot(metadata)
            snapshot.copy(
                turns = loadResumedTurns(snapshot.turns) { turnId ->
                    loadAllTurnItems(api, key.threadId, turnId, buffer)
                },
            )
        } catch (error: Throwable) {
            pendingResumeGoalSnapshots.remove(key)
            throw error
        }
    }

    private suspend fun refreshConversation(
        key: ConversationKey,
        state: MutableStateFlow<ConversationState>,
        failOnError: Boolean = false,
        restoring: AppServerConnection? = null,
    ) {
        val beforeRefresh = state.value
        val buffer = beginConversationEventBuffer(key)
        val backgroundRefresh = terminals.beginBackgroundTerminalRefresh(key)
        state.updateState { it.copy(needsSync = true) }
        try {
            val targetApi = restoring?.let { AppServerApi(it) } ?: api(key.serverId)
            val server = awaitServer(key.serverId)
            val metadata = try {
                pendingResumeGoalSnapshots.add(key)
                targetApi.resumeThread(key.threadId)
            } catch (error: RpcException) {
                pendingResumeGoalSnapshots.remove(key)
                if (!error.isWriterConflict(key.threadId)) throw error
                runtimeQueueRefreshes[key]?.revision?.incrementAndGet()
                removePendingRequests(key.serverId, key.threadId)
                removePendingItemUpdates(key)
                state.updateState { it.asLockedSnapshot(System.currentTimeMillis()) }
                val locked = targetApi.readLockedHistory(key.threadId).toConversationState(server)
                terminals.cancelBackgroundTerminalRefresh(key, backgroundRefresh)
                completeConversationRefresh(key, state, buffer) { current ->
                    current.withRefreshedConversation(locked).asLockedSnapshot(System.currentTimeMillis())
                }
                return
            }
            val snapshot = hydrateSnapshot(key, targetApi, metadata, buffer)
            synchronized(buffer) { buffer.reconcileSnapshot(snapshot.turns) }
            completeConversationRefresh(key, state, buffer) { current ->
                val next = current.withRefreshedConversation(snapshot.toConversationState(server)).copy(errorMessage = null)
                if (!server.engine.capabilities.runtimeTools) {
                    val revision = metadata.optionalString("inputRevision").takeIf { server.engine.capabilities.receipts }
                    next.copy(desktopLive = metadata.desktopLive().takeIf { server.engine.capabilities.desktopControl },
                        desktopModel = metadata.optionalString("desktopModel").takeIf { server.engine.capabilities.desktopQuota },
                        desktopQueue = metadata["desktopQueue"] == JsonPrimitive(true), inputRevision = revision, canAcceptDirectInput = revision != null && next.canAcceptDirectInput == true)
                } else next
            }
            removeRestoredItemUpdates(key, state.value)
            if (!server.engine.capabilities.runtimeTools) {
                val current = state.value
                if (current.parentThreadId == null && current.isRunning != beforeRefresh.isRunning) {
                    val stopped = metadata.requiredObject("thread")["stopped"] == JsonPrimitive(true) || current.desktopLive?.failed == true
                    val status = when {
                        current.isRunning -> ThreadAttention.RUNNING
                        stopped -> ThreadAttention.FAILED
                        else -> ThreadAttention.READY
                    }
                    setThreadAttention(key.serverId, key.threadId, status)
                    if (!current.isRunning) notifyConversation(ConversationNotification(
                        key.serverId, key.threadId, current.title,
                        current.desktopLive?.label ?: if (stopped) "桌面任务已终止" else "桌面任务已结束", status,
                    ))
                }
                pendingResumeGoalSnapshots.remove(key)
                terminals.cancelBackgroundTerminalRefresh(key, backgroundRefresh)
                return
            }
            if (restoring != null) requestRuntimeQueueRefresh(key)
            val backgroundTerminals = runSuspendCatching {
                loadAllBackgroundTerminals(targetApi, key.threadId)
            }.onFailure { restoring?.diagnostics?.warning("restore_background_terminals_failed", it) }
            terminals.completeBackgroundTerminalRefresh(
                key = key,
                state = state,
                buffer = backgroundRefresh,
                result = backgroundTerminals,
            )
        } catch (error: CancellationException) {
            pendingResumeGoalSnapshots.remove(key)
            terminals.cancelBackgroundTerminalRefresh(key, backgroundRefresh)
            completeConversationRefresh(key, state, buffer) { it }
            throw error
        } catch (error: Throwable) {
            pendingResumeGoalSnapshots.remove(key)
            terminals.cancelBackgroundTerminalRefresh(key, backgroundRefresh)
            completeConversationRefresh(key, state, buffer) { current ->
                current.copy(errorMessage = error.toUserFacingError("刷新会话失败"))
            }
            restoring?.diagnostics?.warning("restore_failed", error)
            if (failOnError) throw error
        }
    }

    private fun requestRuntimeQueueRefresh(key: ConversationKey) {
        if (connections.current(key.serverId)?.connection?.capabilities?.runtimeTools != true) return
        val state = conversations[key] ?: return
        if (state.value.needsSync || state.value.lockedSnapshotAt != null || conversationEventBuffers.containsKey(key)) return
        val refresh = runtimeQueueRefreshes.computeIfAbsent(key) { RuntimeQueueRefresh() }
        val revision = refresh.revision.incrementAndGet()
        applicationScope.launch {
            refresh.mutex.withLock {
                if (revision != refresh.revision.get()) return@withLock
                conversations[key]?.updateState {
                    if (revision != refresh.revision.get()) it else
                        it.copy(runtimeStatus = it.runtimeStatus.reduce(RuntimeStatusEvent.QueueChanged))
                }
                val result = runSuspendCatching {
                    val api = api(key.serverId)
                    val entries = mutableListOf<RuntimeQueuedInput>()
                    val cursors = mutableSetOf<String>()
                    var cursor: String? = null
                    do {
                        val page = RuntimeStatusMapper.queuePage(api.listQueuedInputs(key.threadId, cursor))
                        entries += page.data
                        cursor = page.nextCursor
                        check(cursor == null || cursors.add(cursor)) { "输入队列返回了重复的游标" }
                    } while (cursor != null)
                    entries
                }
                // 通知触发了更新读取或连接已断开时，丢弃此请求的旧结果
                if (revision != refresh.revision.get()) return@withLock
                conversations[key]?.updateState { current ->
                    if (revision != refresh.revision.get()) return@updateState current
                    val queue = result.fold(
                        onSuccess = { RuntimeInputQueue(entries = it) },
                        onFailure = {
                            (current.runtimeStatus.queue ?: RuntimeInputQueue()).copy(
                                loading = false,
                                error = it.toUserFacingError("无法同步待处理输入"),
                                stale = true,
                            )
                        },
                    )
                    current.copy(runtimeStatus = current.runtimeStatus.reduce(RuntimeStatusEvent.QueueLoaded(queue)))
                }
            }
        }
    }

    private class RuntimeQueueRefresh {
        val mutex = Mutex()
        val revision = AtomicLong()
    }

    private fun applyBackgroundTerminalChange(
        key: ConversationKey,
        change: BackgroundTerminalChange,
    ) {
        conversations[key]?.updateState { current -> current.applyBackgroundTerminalChange(change) }
    }

    private fun beginConversationEventBuffer(key: ConversationKey): ConversationEventBuffer {
        val buffer = ConversationEventBuffer()
        check(conversationEventBuffers.putIfAbsent(key, buffer) == null) {
            "会话正在恢复：${key.threadId}"
        }
        return buffer
    }

    private fun completeConversationRefresh(
        key: ConversationKey,
        state: MutableStateFlow<ConversationState>,
        buffer: ConversationEventBuffer,
        transform: (ConversationState) -> ConversationState,
    ) {
        synchronized(buffer) {
            if (!buffer.accepting) return
            try {
                state.updateState(transform)
                buffer.events.forEach { event ->
                    applyConversationEvent(key.serverId, key.threadId, event)
                }
            } finally {
                buffer.accepting = false
                buffer.events.clear()
                conversationEventBuffers.remove(key, buffer)
            }
        }
    }

    private fun tryBufferConversationEvent(
        key: ConversationKey,
        event: ConversationEvent,
    ): Boolean {
        val buffer = conversationEventBuffers[key] ?: return false
        synchronized(buffer) {
            if (!buffer.accepting) return false
            buffer.events += event
            return true
        }
    }

    private suspend fun awaitServer(serverId: String): ServerProfile =
        withTimeoutOrNull(SERVER_LOAD_TIMEOUT_MILLIS) {
            serverSettings
                .map { settings -> settings.servers.singleOrNull { it.id == serverId } }
                .first { it != null }
        } ?: error("服务器不存在")

    private fun MutableStateFlow<ConversationState>.updateItem(
        turnId: String,
        itemId: String,
        markActive: Boolean = false,
        transform: (ConversationItem) -> ConversationItem,
    ): Boolean {
        var found = false
        updateState { current ->
            val updated = current.withUpdatedConversationItem(turnId, itemId, markActive, transform)
            found = updated != null
            updated ?: current
        }
        return found
    }

    private fun replayPendingItemUpdates(
        state: MutableStateFlow<ConversationState>,
        route: ItemRoute,
    ) {
        pendingItemUpdates.remove(route)?.forEach { update ->
            check(state.updateItem(route.turnId, route.itemId, update.markActive, update.update::apply)) {
                "无法重放流式事件：${update.method} ${route.turnId}/${route.itemId}"
            }
        }
    }

    private fun removeRestoredItemUpdates(key: ConversationKey, state: ConversationState) {
        val restoredKeys = state.items.mapTo(mutableSetOf(), ConversationItem::key)
        pendingItemUpdates.keys.removeIf { route ->
            route.serverId == key.serverId && route.threadId == key.threadId &&
                ConversationItemKey(route.turnId, route.itemId) in restoredKeys
        }
    }

    private fun removePendingItemUpdates(key: ConversationKey, turnId: String? = null) {
        pendingItemUpdates.keys.removeIf { route ->
            route.serverId == key.serverId && route.threadId == key.threadId &&
                (turnId == null || route.turnId == turnId)
        }
    }

    private fun <T> MutableStateFlow<T>.updateState(transform: (T) -> T) {
        update(transform)
    }

    private fun MutableStateFlow<Map<String, ConnectionStatus>>.updateValue(
        serverId: String,
        status: ConnectionStatus,
    ) {
        update { it + (serverId to status) }
    }

    private fun ServerEvent.paramsOrNull(): JsonObject? = when (this) {
        is ServerEvent.Notification -> params
        is ServerEvent.Request -> params
    }

    private fun respondToServerRequest(
        serverId: String,
        threadId: String,
        key: String,
        result: JsonObject,
        audit: String? = null,
    ) {
        conversations[ConversationKey(serverId, threadId)]?.value?.checkWriterAvailable()
        val route = pendingRequestRoutes[key] ?: error("服务端请求已失效")
        check(route.threadId == threadId) { "服务端请求不属于当前会话" }
        val connection = connections.current(serverId)?.connection ?: error("服务器未连接")
        connection.respond(route.id, result)
        pendingRequestRoutes.remove(key)
        if (audit != null) serverStore.tasks.logApproval(serverId, threadId, audit)
        val conversation = conversations[ConversationKey(serverId, threadId)] ?: return
        conversation.updateState { current ->
            current.copy(pendingRequests = current.pendingRequests.filterNot { it.requestKey == key })
        }
        val current = conversation.value
        setThreadAttention(
            serverId,
            threadId,
            if (current.pendingRequests.isNotEmpty()) ThreadAttention.NEEDS_INPUT
            else if (current.isRunning) ThreadAttention.RUNNING else null,
        )
    }

    private fun List<UserInputPart>.conversationTitle(): String =
        filterIsInstance<UserInputPart.Text>()
            .firstNotNullOfOrNull { text ->
                text.text.lineSequence().firstOrNull(String::isNotBlank)?.trim()
            }
            ?: firstNotNullOfOrNull { input ->
                when (input) {
                    is UserInputPart.Text -> null
                    is UserInputPart.Image, is UserInputPart.UploadedImage, is UserInputPart.LocalImage -> "图片"
                    is UserInputPart.Audio, is UserInputPart.LocalAudio -> "音频"
                    is UserInputPart.Skill -> "使用 Skill：${input.name}"
                    is UserInputPart.Mention -> "提及：${input.name}"
                }
            }
            ?: "新消息"

    private fun requestKey(serverId: String, id: JsonPrimitive): String = "$serverId:${id}"

    private fun bumpThreadRevision(serverId: String) {
        mutableThreadRevisions.increment(serverId)
    }

    private fun bumpFeatureRevision(serverId: String) {
        mutableFeatureRevisions.increment(serverId)
    }

    private fun bumpRateLimitRevision(serverId: String) {
        mutableRateLimitRevisions.increment(serverId)
    }

    private fun MutableStateFlow<Map<String, Long>>.increment(serverId: String) {
        update { current -> current + (serverId to ((current[serverId] ?: 0L) + 1L)) }
    }

    private fun addServerNotice(serverId: String, message: String) {
        mutableServerNotices.update { current ->
            val notices = current[serverId].orEmpty() +
                ConversationNotice(UUID.randomUUID().toString(), message)
            current + (serverId to notices.takeLast(MAX_NOTICES))
        }
    }

    @Synchronized
    private fun setThreadAttention(serverId: String, threadId: String, attention: ThreadAttention?) {
        serverStore.tasks.record(serverId, threadId, attention)
        mutableThreadAttention.update { current ->
            val serverAttention = current[serverId].orEmpty()
            val updated = if (attention == null) serverAttention - threadId
            else serverAttention + (threadId to ThreadAttentionState(attention, threadAttentionRevision.incrementAndGet()))
            if (updated.isEmpty()) current - serverId else current + (serverId to updated)
        }
    }

    internal fun markUnread(server: String, thread: String) {
        if (mutableThreadAttention.value[server]?.get(thread) == null)
            setThreadAttention(server, thread, ThreadAttention.READY)
    }

    internal fun markThreadViewed(serverId: String, threadId: String) {
        val attention = mutableThreadAttention.value[serverId]?.get(threadId)?.attention
        if (attention == ThreadAttention.READY || attention == ThreadAttention.FAILED) {
            setThreadAttention(serverId, threadId, null)
        }
    }

    private fun PendingServerRequest.notificationMessage(): String = when (this) {
        is PendingServerRequest.Approval -> if (type == ApprovalType.COMMAND_EXECUTION) {
            "命令等待确认"
        } else {
            "文件修改等待确认"
        }

        is PendingServerRequest.Questions -> "Codex 需要你的回答"
        is PendingServerRequest.McpElicitation -> "$serverName 请求确认"
        is PendingServerRequest.Permissions -> "权限请求等待处理"
    }

    private data class ConversationKey(val serverId: String, val threadId: String)

    private data class ItemRoute(
        val serverId: String,
        val threadId: String,
        val turnId: String,
        val itemId: String,
    )

    private data class PendingItemUpdate(
        val method: String,
        val markActive: Boolean,
        val update: ConversationItemUpdate,
    )

    private data class PendingRequestRoute(val id: JsonPrimitive, val threadId: String, val turnId: String?)

    private class ManagedConnection(
        val connection: AppServerConnection,
        var observers: List<Job> = emptyList(),
    )

    private companion object {
        const val LOG_TAG = "AgentRepository"
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_REQUEST = -32600
        const val SERVER_LOAD_TIMEOUT_MILLIS = 5_000L
        val SUPPORTED_SERVER_REQUESTS = setOf(
            "item/commandExecution/requestApproval",
            "item/fileChange/requestApproval",
            "item/tool/requestUserInput",
            "mcpServer/elicitation/request",
            "item/permissions/requestApproval",
        )
    }
}

internal fun completedThreadAttention(
    hasError: Boolean,
    isViewed: Boolean,
): ThreadAttention? = if (isViewed) {
    null
} else if (hasError) {
    ThreadAttention.FAILED
} else {
    ThreadAttention.READY
}
