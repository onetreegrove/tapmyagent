package com.tapmyagent.android.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tapmyagent.android.domain.ActivityGroup
import com.tapmyagent.android.domain.ActivityProject
import com.tapmyagent.android.domain.ActivitySnapshotChanged
import com.tapmyagent.android.domain.ActivityTime
import com.tapmyagent.android.domain.ActivityWindow
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ConversationNotice
import com.tapmyagent.android.domain.DraftKey
import com.tapmyagent.android.domain.DraftRepository
import com.tapmyagent.android.domain.DraftSummary
import com.tapmyagent.android.domain.DraftTarget
import com.tapmyagent.android.domain.GROUP_PAGE_SIZE
import com.tapmyagent.android.domain.GatewayProfile
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.ServerProfile
import com.tapmyagent.android.domain.ThreadAttentionState
import com.tapmyagent.android.domain.ThreadSummary
import com.tapmyagent.android.domain.UserFacingError
import com.tapmyagent.android.domain.matchesProject
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.util.toUserFacingError
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun Flow<Map<String, Long>>.revisionsFor(serverId: String) =
    map { it[serverId] }.distinctUntilChanged().drop(1)

data class ThreadFilter(
    val searchTerm: String = "",
    val showArchived: Boolean = false,
    val searching: Boolean = false,
) {
    val isRecent: Boolean
        get() = !searching && searchTerm.isBlank() && !showArchived
}

enum class ThreadFeedLoadState {
    IDLE,
    LOADING,
    REFRESHING,
}

@kotlinx.serialization.Serializable
data class ThreadFeed(
    val threads: List<ThreadSummary> = emptyList(),
    val loadState: ThreadFeedLoadState = ThreadFeedLoadState.IDLE,
    val projects: List<ActivityProject> = emptyList(),
    val times: List<ActivityTime> = emptyList(),
    val pages: Map<String, GroupFeed> = emptyMap(),
    val window: ActivityWindow = ActivityWindow.local(),
    val missingDraftIds: Set<String> = emptySet(),
    val cached: Boolean = false,
    val focus: ThreadSummary? = null,
    val snapshotId: String? = null,
) {
    fun groups(byProject: Boolean): List<ActivityGroup> = if (byProject) projects else times

    fun find(id: String?): ThreadSummary? {
        if (id == null) return null
        return threads.find { it.id == id } ?: focus?.takeIf { it.id == id } ?: pages.values.firstNotNullOfOrNull { page ->
            if (page.stale) null else page.threads.find { it.id == id }
        }
    }
}

@kotlinx.serialization.Serializable
data class GroupFeed(
    val threads: List<ThreadSummary> = emptyList(),
    val nextCursor: String? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val stale: Boolean = false,
    val targetSize: Int = threads.size,
) {
    fun requesting(more: Boolean): GroupFeed {
        val target = if (more && !failed && !stale) threads.size + GROUP_PAGE_SIZE
            else maxOf(GROUP_PAGE_SIZE, threads.size, targetSize)
        return copy(loading = true, failed = false, targetSize = target)
    }
}

data class ThreadQuery(
    val serverId: String,
    val filter: ThreadFilter = ThreadFilter(),
)

data class HomeUiState(
    val servers: List<ServerProfile> = emptyList(),
    val gateways: List<GatewayProfile> = emptyList(),
    val activeServerId: String? = null,
    val connectionStatuses: Map<String, ConnectionStatus> = emptyMap(),
    val filter: ThreadFilter = ThreadFilter(),
    val byProject: Boolean = false,
    val choices: GroupChoices = GroupChoices(),
    val filterChoices: GroupChoices = GroupChoices(),
    val selected: String? = null,
    val recentFeed: ThreadFeed = ThreadFeed(),
    val filteredFeed: ThreadFeed = ThreadFeed(),
    val models: List<ModelOption> = emptyList(),
    val serverNotices: List<ConversationNotice> = emptyList(),
    val threadAttention: Map<String, ThreadAttentionState> = emptyMap(),
    val allAttention: Map<String, Map<String, ThreadAttentionState>> = emptyMap(),
    val drafts: List<DraftSummary> = emptyList(),
    val errorMessage: UserFacingError? = null,
) {
    val visibleFeed: ThreadFeed
        get() = if (filter.isRecent) recentFeed else filteredFeed

    val threads: List<ThreadSummary>
        get() = visibleFeed.threads

    val recentThreads: List<ThreadSummary>
        get() = recentFeed.threads

    val groups: List<ActivityGroup>
        get() = visibleFeed.groups(byProject)

    val expanded: Set<String>
        get() {
            val manual = (if (filter.isRecent) choices else filterChoices).forView(byProject)
            val active = visibleFeed.find(selected)?.groupKey(byProject)
            return groups.filter { group ->
                manual[group.preferenceId] ?: (searchTerm.isNotBlank() || !byProject || group.key == active)
            }.mapTo(mutableSetOf()) { it.key }
        }

    val draftIds: Set<String>
        get() = drafts.mapNotNullTo(mutableSetOf()) { draft ->
            if (draft.key.serverId == activeServerId) (draft.key.target as? DraftTarget.Thread)?.id else null
        }

    val recentProjects: List<ActivityProject>
        get() = recentFeed.projects.filter { it.path.isNotBlank() }

    val searchTerm: String
        get() = filter.searchTerm

    val showArchived: Boolean
        get() = filter.showArchived

    val isLoading: Boolean
        get() = visibleFeed.loadState == ThreadFeedLoadState.LOADING

    val isRefreshing: Boolean
        get() = visibleFeed.loadState == ThreadFeedLoadState.REFRESHING

    val activeServer: ServerProfile?
        get() = servers.singleOrNull { it.id == activeServerId }

    fun draftProject(draft: DraftSummary): ActivityProject? {
        val server = activeServer ?: return null
        if (draft.key.serverId != server.id) return null
        return recentProjects.singleOrNull {
            (it.projectId != null || it.path == draft.cwd) &&
                draft.key.matchesProject(server.webSocketUrl, draft.cwd, it.projectId)
        }
    }

    val activeDrafts: List<DraftSummary>
        get() = drafts.filter { it.key.serverId == activeServerId }
}

sealed interface HomeEvent {
    data class OpenConversation(val serverId: String, val threadId: String, val turn: String? = null, val item: String? = null) : HomeEvent
    data class ConversationRemoved(val serverId: String, val threadId: String) : HomeEvent
}

class HomeViewModel(
    private val repository: AgentRepository,
    private val draftRepository: DraftRepository,
) : ViewModel() {
    internal val tasks get() = repository.tasks
    internal val cache get() = repository.cache
    internal suspend fun searchBatch(server: String, params: kotlinx.serialization.json.JsonObject) = repository.search(server, params)
    internal fun openHit(server: String, thread: String, turn: String?, item: String?) {
        if (server != state.value.activeServerId) selectServer(server)
        mutableEvents.trySend(HomeEvent.OpenConversation(server, thread, turn, item))
    }
    internal fun rememberPath(server: String, path: String) {
        tasks.rememberProject(server, "custom")
        viewModelScope.launch { cache.write(server, "path", path) }
    }

    internal fun unread(server: String, thread: String) = repository.markUnread(server, thread)
    internal suspend fun pins(server: String) = repository.taskThreads(server).filter { it.id in tasks.pinned(server) }
    private val diskJson = Json { encodeDefaults = true }
    private val feeds = mutableMapOf<String, ThreadFeed>()
    private val mutableState = MutableStateFlow(HomeUiState())
    private val mutableEvents = Channel<HomeEvent>(Channel.BUFFERED)
    private var refreshJob: Job? = null
    private var searchJob: Job? = null
    private val groupJobs = mutableMapOf<String, Job>()
    private val pageSlots = Semaphore(4)
    private var focusJob: Job? = null
    private var revisionJob: Job? = null

    val state: StateFlow<HomeUiState> = mutableState
    val events = mutableEvents.receiveAsFlow()

    init {
        viewModelScope.launch {
            state.map { it.activeServerId to it.recentFeed }.distinctUntilChanged().collectLatest { (server, feed) ->
                if (server == null || feed.snapshotId == null || feed.cached || feed.loadState != ThreadFeedLoadState.IDLE) return@collectLatest
                delay(400)
                withContext(Dispatchers.IO) { cache.write(server, "list", diskJson.encodeToString(feed)) }
            }
        }
        viewModelScope.launch {
            combine(
                repository.serverSettings,
                repository.activeServerId,
                repository.connectionStatuses,
                repository.serverNotices,
                repository.threadAttention,
            ) { settings, activeServerId, connectionStatuses, notices, attention ->
                HomeDependencies(
                    settings.servers,
                    settings.gateways,
                    activeServerId,
                    connectionStatuses,
                    notices[activeServerId].orEmpty(),
                    attention[activeServerId].orEmpty(),
                )
            }.collect { value ->
                mutableState.update {
                    it.copy(
                        servers = value.servers,
                        gateways = value.gateways,
                        connectionStatuses = value.connectionStatuses,
                        serverNotices = value.notices,
                        threadAttention = value.threadAttention,
                        allAttention = repository.threadAttention.value,
                    )
                }
            }
        }
        viewModelScope.launch {
            draftRepository.summaries.collect { drafts ->
                val previous = state.value.draftIds
                mutableState.update { it.copy(drafts = drafts) }
                val current = state.value
                if (current.filter.isRecent && current.draftIds.any { it !in previous } && refreshJob?.isActive != true) {
                    current.activeServerId?.let { requestLoad(it, refreshIndex = false) }
                }
            }
        }
        viewModelScope.launch {
            state.map { it.activeServerId to it.connectionStatuses[it.activeServerId] }.distinctUntilChanged().collectLatest { (server, status) ->
                if (server != null && status is ConnectionStatus.Connected && state.value.recentFeed.cached) {
                    delay(350)
                    if (state.value.recentFeed.cached) reloadIfIdle()
                }
            }
        }
        viewModelScope.launch {
            repository.activeServerId.collectLatest { serverId ->
                val old = state.value
                old.activeServerId?.let { if (old.recentFeed.snapshotId != null) feeds[it] = old.recentFeed }
                feeds.keys.retainAll(repository.servers.value.map { it.id }.toSet())
                refreshJob?.cancel()
                searchJob?.cancel()
                cancelGroups()
                revisionJob?.cancel()
                focusJob?.cancel()
                if (serverId == null) {
                    mutableState.update {
                        it.copy(
                            activeServerId = null,
                            selected = null,
                            choices = GroupChoices(),
                            filterChoices = GroupChoices(),
                            filter = ThreadFilter(),
                            recentFeed = ThreadFeed(),
                            filteredFeed = ThreadFeed(),
                            models = emptyList(),
                        )
                    }
                } else {
                    mutableState.update {
                        it.copy(
                            activeServerId = serverId,
                            byProject = repository.activityByProject(serverId),
                            selected = null,
                            choices = GroupChoices(
                                time = repository.activityOverrides(serverId, false),
                                projects = repository.activityOverrides(serverId, true),
                            ),
                            filterChoices = GroupChoices(),
                            filter = ThreadFilter(),
                            recentFeed = ThreadFeed(),
                            filteredFeed = ThreadFeed(),
                            models = emptyList(),
                        )
                    }
                    val memory = feeds[serverId] ?: withContext(Dispatchers.IO) {
                        cache.read(serverId, "list")?.let { runCatching { Json.decodeFromString<ThreadFeed>(it) }.getOrNull() }
                    }
                    if (memory != null && state.value.recentFeed.snapshotId == null) {
                        mutableState.update { it.copy(recentFeed = memory.copy(cached = true,
                            loadState = ThreadFeedLoadState.IDLE,
                            pages = memory.pages.mapValues { (_, page) -> page.copy(loading = false) })) }
                    }
                    revisionJob = viewModelScope.launch {
                        repository.threadRevisions.revisionsFor(serverId).collectLatest {
                            delay(450)
                            requestLoad(serverId)
                        }
                    }
                    requestLoad(serverId)
                    loadModels(serverId)
                }
            }
        }
    }

    fun selectServer(serverId: String) {
        if (serverId == state.value.activeServerId) showRecent()
        viewModelScope.launch {
            runSuspendCatching { repository.selectServer(serverId) }
                .onFailure(::showError)
        }
    }

    fun refreshGateway(id: String) {
        viewModelScope.launch {
            runSuspendCatching { repository.refreshGateway(id) }.onFailure(::showError)
        }
    }

    fun reconnectServer(serverId: String) {
        viewModelScope.launch {
            // ConnectionCoordinator publishes failures to connectionStatuses before rethrowing them.
            runSuspendCatching { repository.connect(serverId) }
        }
    }

    fun removeServer(serverId: String) {
        viewModelScope.launch {
            runSuspendCatching {
                repository.removeGateway(serverId).forEach { draftRepository.deleteServer(it) }
            }
                .onFailure(::showError)
        }
    }

    fun reloadThreads() {
        mutableState.value.activeServerId?.let(::requestLoad)
    }

    fun reloadIfIdle() {
        if (refreshJob?.isActive != true && searchJob?.isActive != true &&
            groupJobs.values.none { it.isActive }) reloadThreads()
    }

    fun refresh() {
        val state = mutableState.value
        val serverId = state.activeServerId ?: return
        if (state.isLoading || state.isRefreshing) return
        requestLoad(serverId, isRefresh = true)
    }

    fun enterSearch() = filter(ThreadFilter(searching = true))

    fun search(term: String) = filter(state.value.filter.copy(searchTerm = term, searching = true))

    fun setArchived(show: Boolean) = filter(state.value.filter.copy(showArchived = show, searching = true))

    fun showRecent() = filter(ThreadFilter())

    private fun filter(filter: ThreadFilter) {
        val old = state.value
        val server = old.activeServerId ?: return
        if (old.filter == filter) return
        searchJob?.cancel()
        cancelGroups()
        refreshJob?.cancel()
        val seedSearch = old.filter.isRecent && filter.searchTerm.isBlank() && !filter.showArchived &&
            old.recentFeed.projects.isNotEmpty() && old.recentFeed.loadState == ThreadFeedLoadState.IDLE
        val recent = old.recentFeed.copy(
            loadState = ThreadFeedLoadState.IDLE,
            pages = old.recentFeed.pages.mapValues { (_, page) ->
                if (page.loading) page.copy(loading = false, stale = true) else page
            },
        )
        mutableState.update {
            it.copy(
                filter = filter,
                byProject = if (filter.isRecent) repository.activityByProject(server) else it.byProject,
                filterChoices = if (filter.searchTerm.isBlank() && !filter.showArchived) it.choices else GroupChoices(),
                recentFeed = recent,
                filteredFeed = when {
                    seedSearch -> recent
                    filter.isRecent -> ThreadFeed()
                    else -> ThreadFeed(loadState = ThreadFeedLoadState.LOADING)
                },
            )
        }
        if (seedSearch) {
            loadExpanded()
            return
        }
        searchJob = viewModelScope.launch {
            if (filter.searchTerm.isNotBlank()) delay(250)
            requestLoad(server, refreshIndex = filter.showArchived != old.showArchived || filter.isRecent)
        }
    }

    fun changeView(byProject: Boolean) {
        val server = state.value.activeServerId ?: return
        mutableState.update { it.copy(byProject = byProject) }
        if (state.value.filter.isRecent) repository.setActivityByProject(server, byProject)
        loadExpanded()
    }

    fun toggleGroup(key: String) {
        val current = state.value
        val group = current.groups.firstOrNull { it.key == key } ?: return
        setGroups(listOf(group), key !in current.expanded)
    }

    fun expandAll(expand: Boolean) = setGroups(state.value.groups, expand)

    private fun setGroups(groups: List<ActivityGroup>, expand: Boolean) {
        val server = state.value.activeServerId ?: return
        mutableState.update { it.chooseGroups(groups, expand) }
        val current = state.value
        if (current.filter.isRecent) {
            repository.setActivityOverrides(server, current.byProject, current.choices.forView(current.byProject))
        }
        if (expand) loadExpanded()
    }

    private fun loadExpanded(allowRecovery: Boolean = true) {
        val current = state.value
        val open = current.expanded
        current.groups.filter { it.count > 0 && it.key in open }.forEach { loadGroup(it.key, allowRecovery = allowRecovery) }
    }

    fun focusThread(id: String?) {
        focusJob?.cancel()
        mutableState.update { it.copy(selected = id) }
        val current = state.value
        val server = current.activeServerId ?: return
        if (id == null) return
        val known = current.recentFeed.find(id) ?: current.filteredFeed.find(id)?.takeUnless { current.showArchived }
        if (known != null) {
            mutableState.update { it.copy(recentFeed = it.recentFeed.copy(focus = known)) }
            loadExpanded()
        } else if (current.recentFeed.loadState == ThreadFeedLoadState.IDLE) {
            focusJob = viewModelScope.launch {
                runSuspendCatching {
                    repository.activityPage(server, focusId = id, window = current.recentFeed.window,
                        snapshotId = current.recentFeed.snapshotId).focus
                }.onSuccess { thread ->
                    if (state.value.activeServerId != server || state.value.selected != id ||
                        state.value.recentFeed.window != current.recentFeed.window ||
                        state.value.recentFeed.snapshotId != current.recentFeed.snapshotId) return@onSuccess
                    updateFeed(ThreadQuery(server)) { it.copy(focus = thread) }
                    loadExpanded()
                }.onFailure { error ->
                    if (error is ActivitySnapshotChanged && state.value.selected == id) {
                        recoverSnapshot(ThreadQuery(server), current.recentFeed.snapshotId)
                    }
                }
            }
        }
    }

    private fun recoverSnapshot(query: ThreadQuery, snapshotId: String?) {
        val current = state.value
        if (current.isVisible(query) && current.visibleFeed.snapshotId == snapshotId && refreshJob?.isActive != true) {
            requestLoad(query.serverId, refreshIndex = false, allowRecovery = false)
        }
    }

    private fun cancelGroups() {
        groupJobs.values.forEach { it.cancel() }
        groupJobs.clear()
    }

    fun loadGroup(key: String, more: Boolean = false, allowRecovery: Boolean = true) {
        val current = state.value
        val query = ThreadQuery(current.activeServerId ?: return, current.filter)
        val feed = current.visibleFeed
        if (current.groups.none { it.key == key && it.count > 0 }) return
        val old = feed.pages[key]
        if (old?.loading == true || (!more && old != null && !old.failed && !old.stale)) return
        if (more && old?.nextCursor == null && old?.failed != true && old?.stale != true) return
        val previous = old ?: GroupFeed()
        groupJobs[key]?.cancel()
        groupJobs[key] = viewModelScope.launch {
            fun publish(page: GroupFeed) = updateFeed(query) { it.copy(pages = it.pages + (key to page)) }
            val request = previous.requesting(more)
            publish(request)
            runSuspendCatching {
                val rows = if (previous.stale) mutableListOf() else previous.threads.toMutableList()
                var cursor = if (previous.stale) null else previous.nextCursor
                do {
                    val page = pageSlots.withPermit {
                        repository.activityPage(query.serverId, cursor, key, query.filter.showArchived,
                            query.filter.searchTerm, window = feed.window, snapshotId = feed.snapshotId)
                    }
                    rows += page.data
                    cursor = page.nextCursor
                } while (cursor != null && rows.size < request.targetSize)
                GroupFeed(rows.distinctBy(ThreadSummary::id), cursor)
            }.onSuccess(::publish).onFailure { error ->
                val reset = error is ActivitySnapshotChanged
                publish(request.copy(loading = false, failed = true, stale = reset || request.stale))
                if (reset && allowRecovery) recoverSnapshot(query, feed.snapshotId)
            }
        }
    }

    fun checkCalendar() {
        val current = state.value
        if (current.visibleFeed.window != ActivityWindow.local() && refreshJob?.isActive != true) {
            current.activeServerId?.let { requestLoad(it, refreshIndex = false) }
        }
    }

    fun forkConversation(threadId: String) {
        val serverId = mutableState.value.activeServerId ?: return
        viewModelScope.launch {
            runSuspendCatching { repository.forkConversation(serverId, threadId) }
                .onSuccess { mutableEvents.send(HomeEvent.OpenConversation(serverId, it)) }
                .onFailure(::showError)
        }
    }

    fun renameConversation(threadId: String, name: String) {
        val serverId = mutableState.value.activeServerId ?: return
        viewModelScope.launch {
            runSuspendCatching {
                repository.renameConversation(serverId, threadId, name)
                draftRepository.renameThread(serverId, threadId, name.trim())
            }
                .onSuccess { reloadThreads() }
                .onFailure(::showError)
        }
    }

    fun archiveConversation(threadId: String) {
        val serverId = mutableState.value.activeServerId ?: return
        val archived = mutableState.value.showArchived
        viewModelScope.launch {
            runSuspendCatching {
                if (archived) repository.unarchiveConversation(serverId, threadId)
                else repository.archiveConversation(serverId, threadId)
            }.onSuccess {
                reloadThreads()
                if (!archived) mutableEvents.send(HomeEvent.ConversationRemoved(serverId, threadId))
            }.onFailure(::showError)
        }
    }

    fun deleteConversation(threadId: String) {
        val serverId = mutableState.value.activeServerId ?: return
        viewModelScope.launch {
            runSuspendCatching { repository.deleteConversation(serverId, threadId) }
                .onSuccess {
                    runSuspendCatching {
                        draftRepository.delete(DraftKey(serverId, DraftTarget.Thread(threadId)))
                    }.onFailure(::showError)
                    reloadThreads()
                    mutableEvents.send(HomeEvent.ConversationRemoved(serverId, threadId))
                }
                .onFailure(::showError)
        }
    }

    fun deleteDraft(key: DraftKey) {
        viewModelScope.launch {
            runSuspendCatching { draftRepository.delete(key) }
                .onFailure(::showError)
        }
    }

    fun clearError() {
        mutableState.update { it.copy(errorMessage = null) }
    }

    private suspend fun loadThreads(query: ThreadQuery, isRefresh: Boolean, refreshIndex: Boolean, allowRecovery: Boolean) {
        val current = state.value
        val window = ActivityWindow.local()
        val focus = current.selected
        val drafts = if (query.filter.isRecent) current.draftIds else emptySet()
        updateFeed(query) {
            it.copy(loadState = when {
                isRefresh -> ThreadFeedLoadState.REFRESHING
                it.projects.isEmpty() -> ThreadFeedLoadState.LOADING
                else -> ThreadFeedLoadState.IDLE
            })
        }
        runSuspendCatching {
            repository.activityPage(
                query.serverId, archived = query.filter.showArchived, searchTerm = query.filter.searchTerm,
                refresh = refreshIndex, focusId = focus, window = window, draftIds = drafts,
                knownSnapshot = current.visibleFeed.snapshotId,
            )
        }.onSuccess { catalog ->
            if (state.value.isVisible(query)) cancelGroups()
            updateFeed(query) { before -> before.refreshed(catalog, window) }
            if (state.value.isVisible(query)) {
                if (focus != state.value.selected) focusThread(state.value.selected)
                loadExpanded(allowRecovery)
                if (query.filter.isRecent && state.value.draftIds.any { it !in drafts }) {
                    requestLoad(query.serverId, refreshIndex = false)
                }
            }
        }.onFailure { error ->
            updateFeed(query) { it.copy(loadState = ThreadFeedLoadState.IDLE) }
            if (state.value.isVisible(query)) showError(error)
        }
    }

    private fun loadModels(serverId: String) {
        viewModelScope.launch {
            runSuspendCatching { repository.models(serverId) }
                .onSuccess { models ->
                    if (mutableState.value.activeServerId == serverId) mutableState.update { it.copy(models = models) }
                }
        }
    }

    private fun requestLoad(
        serverId: String, isRefresh: Boolean = false, refreshIndex: Boolean = true, allowRecovery: Boolean = true,
    ) {
        val state = mutableState.value
        if (state.activeServerId != serverId) return
        val query = ThreadQuery(serverId, state.filter)
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch { loadThreads(query, isRefresh, refreshIndex, allowRecovery) }
    }

    private fun updateFeed(query: ThreadQuery, transform: (ThreadFeed) -> ThreadFeed) {
        mutableState.update { it.withFeed(query, transform) }
    }

    private fun showError(error: Throwable) {
        mutableState.update { it.copy(errorMessage = error.toUserFacingError()) }
    }

    private data class HomeDependencies(
        val servers: List<ServerProfile>,
        val gateways: List<GatewayProfile>,
        val activeServerId: String?,
        val connectionStatuses: Map<String, ConnectionStatus>,
        val notices: List<ConversationNotice>,
        val threadAttention: Map<String, ThreadAttentionState>,
    )

    companion object {
        fun factory(
            repository: AgentRepository,
            draftRepository: DraftRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { HomeViewModel(repository, draftRepository) }
        }
    }
}

internal fun HomeUiState.isVisible(query: ThreadQuery): Boolean =
    activeServerId == query.serverId && filter == query.filter

internal fun HomeUiState.withFeed(
    query: ThreadQuery,
    transform: (ThreadFeed) -> ThreadFeed,
): HomeUiState {
    if (activeServerId != query.serverId) return this
    return if (query.filter.isRecent) {
        copy(recentFeed = transform(recentFeed))
    } else if (filter == query.filter) {
        copy(filteredFeed = transform(filteredFeed))
    } else {
        this
    }
}
