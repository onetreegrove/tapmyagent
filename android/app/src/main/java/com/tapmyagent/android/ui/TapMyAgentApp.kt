package com.tapmyagent.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DismissibleNavigationDrawer
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.tapmyagent.android.ConversationTarget
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.DraftRepository
import com.tapmyagent.android.domain.QueueWithdrawalCoordinator
import com.tapmyagent.android.domain.QuickPhraseRepository
import com.tapmyagent.android.ui.components.AppNavigationDrawer
import com.tapmyagent.android.ui.components.AppNavigationDrawerWidth
import com.tapmyagent.android.ui.components.DrawerActiveTarget
import com.tapmyagent.android.ui.components.FloatingNoticeHost
import com.tapmyagent.android.ui.components.LocalPageNoticesVisible
import com.tapmyagent.android.ui.components.NoticeHostEffect
import com.tapmyagent.android.ui.components.NoticeMaxWidth
import com.tapmyagent.android.ui.components.navigationAttention
import com.tapmyagent.android.ui.components.rememberNoticeHostState
import com.tapmyagent.android.ui.quickphrases.QuickPhraseViewModel
import com.tapmyagent.android.ui.ratelimits.RateLimitsUiState
import com.tapmyagent.android.ui.ratelimits.RateLimitsViewModel
import com.tapmyagent.android.ui.screens.chat.ChatImageLoader
import com.tapmyagent.android.ui.screens.chat.ChatScreen
import com.tapmyagent.android.ui.screens.chat.ChatViewModel
import com.tapmyagent.android.ui.screens.chat.LocalChatImageLoader
import com.tapmyagent.android.ui.screens.home.HomeEvent
import com.tapmyagent.android.ui.screens.home.HomeScreen
import com.tapmyagent.android.ui.screens.home.HomeViewModel
import com.tapmyagent.android.ui.screens.home.NewTaskEvent
import com.tapmyagent.android.ui.screens.home.NewTaskViewModel
import com.tapmyagent.android.ui.screens.hub.ServerHubScreen
import com.tapmyagent.android.ui.screens.hub.ServerHubViewModel
import com.tapmyagent.android.ui.screens.proxies.ProxyEditorScreen
import com.tapmyagent.android.ui.screens.proxies.ProxyEditorViewModel
import com.tapmyagent.android.ui.screens.proxies.ProxyListScreen
import com.tapmyagent.android.ui.screens.proxies.ProxyListViewModel
import com.tapmyagent.android.ui.screens.servers.ServerEditorScreen
import com.tapmyagent.android.ui.screens.servers.ServerEditorViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

private val MainContentMinWidth = 600.dp
private val WideDrawerThreshold = AppNavigationDrawerWidth + MainContentMinWidth

@Serializable
internal data class NewTaskRoute(
    val serverId: String? = null,
    val cwd: String? = null,
    val projectId: String? = null,
    val draftId: String? = null,
)

@Serializable
private data class ServerEditorRoute(val serverId: String? = null)

@Serializable
private data object ProxyListRoute

@Serializable
private data class ProxyEditorRoute(val proxyId: String? = null)

@Serializable
private data class ChatRoute(
    val serverId: String,
    val threadId: String,
    val announcement: String? = null,
    val focusRequest: Boolean = false,
    val turn: String? = null,
    val item: String? = null,
)

@Serializable
private data class ServerHubRoute(val serverId: String, val cwd: String? = null)

@Composable
fun TapMyAgentApp(
    repository: AgentRepository,
    draftRepository: DraftRepository,
    queueWithdrawalCoordinator: QueueWithdrawalCoordinator,
    quickPhraseRepository: QuickPhraseRepository,
    notificationTargets: Flow<ConversationTarget> = emptyFlow(),
    navController: NavHostController = rememberNavController(),
) {
    val resend by repository.resendPrompt.collectAsStateWithLifecycle()
    resend?.let { prompt ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { prompt.answer.complete(false) },
            title = { androidx.compose.material3.Text("确认重新发送？") },
            text = {
                androidx.compose.material3.Text(
                    prompt.title.take(90) + "\n\n未在近期历史中找到上次发送的消息。它仍可能已送达，重发可能导致重复执行。",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { prompt.answer.complete(true) }) {
                    androidx.compose.material3.Text("仍要重发")
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { prompt.answer.complete(false) }) {
                    androidx.compose.material3.Text("取消")
                }
            },
        )
    }
    val homeViewModel: HomeViewModel = viewModel(
        factory = HomeViewModel.factory(repository, draftRepository),
    )
    val homeState by homeViewModel.state.collectAsStateWithLifecycle()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val unavailable by repository.unavailableGateways.collectAsStateWithLifecycle()
    val proxies by repository.proxies.collectAsStateWithLifecycle()
    homeState.gateways.forEach { gateway ->
        androidx.compose.runtime.key(gateway.id) {
            LaunchedEffect(lifecycle, gateway.id, gateway.proxyId, proxies.find { it.id == gateway.proxyId }?.version) {
                lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                    repository.watchGateway(gateway.id)
                }
            }
        }
    }
    val quickPhraseViewModel: QuickPhraseViewModel = viewModel(
        factory = QuickPhraseViewModel.factory(quickPhraseRepository),
    )
    val rateLimitsViewModel: RateLimitsViewModel = viewModel(factory = RateLimitsViewModel.factory(repository))
    val rateLimitsStates by rateLimitsViewModel.state.collectAsStateWithLifecycle()
    val modalDrawerState = rememberDrawerState(DrawerValue.Closed)
    val wideDrawerState = rememberDrawerState(DrawerValue.Open)
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val noticeState = rememberNoticeHostState()
    NoticeHostEffect(noticeState)
    val scope = rememberCoroutineScope()
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val activeDrawerTarget = currentBackStackEntry?.arguments?.let { arguments ->
        val serverId = arguments.getString("serverId") ?: homeState.activeServerId
        when {
            serverId == null -> null
            arguments.getString("threadId") != null -> DrawerActiveTarget.Thread(
                serverId = serverId,
                threadId = requireNotNull(arguments.getString("threadId")),
            )

            else -> null
        }
    }

    LaunchedEffect(homeState.activeServerId, activeDrawerTarget) {
        val target = activeDrawerTarget
        homeViewModel.focusThread(target?.takeIf { it.serverId == homeState.activeServerId }?.threadId)
    }

    fun openNewTask(
        serverId: String? = null,
        cwd: String? = null,
        projectId: String? = null,
        draftId: String? = null,
    ) {
        serverId?.let { repository.tasks.rememberThread(it, null) }
        navController.navigate(
            NewTaskRoute(
                serverId = serverId,
                cwd = cwd?.takeIf(String::isNotBlank),
                projectId = projectId,
                draftId = draftId,
            ),
        ) {
            popUpTo<NewTaskRoute> { inclusive = true }
        }
    }

    fun openConversation(serverId: String, threadId: String, announcement: String? = null, focusRequest: Boolean = false, turn: String? = null, item: String? = null) {
        navController.navigate(ChatRoute(serverId, threadId, announcement, focusRequest, turn, item)) {
            popUpTo<NewTaskRoute> { inclusive = false }
            launchSingleTop = true
        }
    }

    fun replaceNewTaskWithConversation(serverId: String, threadId: String) {
        navController.navigate(ChatRoute(serverId, threadId)) {
            popUpTo<NewTaskRoute> { inclusive = true }
            launchSingleTop = true
        }
    }

    val initialRouteChecked = androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf(false)
    }
    LaunchedEffect(currentBackStackEntry, homeState.activeServerId) {
        val entry = currentBackStackEntry ?: return@LaunchedEffect
        val active = homeState.activeServerId ?: return@LaunchedEffect
        if (initialRouteChecked.value) return@LaunchedEffect
        initialRouteChecked.value = true
        if (entry.destination.hasRoute<NewTaskRoute>() && entry.arguments?.getString("serverId") == null) {
            repository.tasks.lastThread(active)?.let { openConversation(active, it) }
        }
    }
    LaunchedEffect(homeViewModel) {
        homeViewModel.events.collect { event ->
            when (event) {
                is HomeEvent.OpenConversation -> {
                    modalDrawerState.close()
                    openConversation(event.serverId, event.threadId, turn = event.turn, item = event.item)
                }
                is HomeEvent.ConversationRemoved -> {
                    val arguments = navController.currentBackStackEntry?.arguments
                    val currentServerId = arguments?.getString("serverId")
                    val currentThreadId = arguments?.getString("threadId")
                    if (currentServerId == event.serverId && currentThreadId == event.threadId) {
                        openNewTask(event.serverId)
                    }
                }
            }
        }
    }
    LaunchedEffect(notificationTargets) {
        notificationTargets.collect { target ->
            initialRouteChecked.value = true
            homeViewModel.selectServer(target.serverId)
            openConversation(target.serverId, target.threadId, focusRequest = target.focusRequest)
        }
    }
    LaunchedEffect(homeState.errorMessage) {
        homeState.errorMessage?.let { error ->
            noticeState.showError(error)
            homeViewModel.clearError()
        }
    }
    LaunchedEffect(homeState.serverNotices.lastOrNull()?.id) {
        homeState.serverNotices.lastOrNull()?.let { noticeState.showMessage(it.message, it.technicalDetails) }
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
    ) {
        val isWideLayout = maxWidth >= WideDrawerThreshold
        val drawerState = if (isWideLayout) wideDrawerState else modalDrawerState
        val drawerVisible = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
        val capabilities = homeState.activeServer?.engine?.capabilities
        val watch = capabilities?.watch == true
        val watchingHome = capabilities != null && !(capabilities.newThreads && capabilities.runtimeTools) &&
            currentBackStackEntry?.destination?.hasRoute<NewTaskRoute>() == true
        LaunchedEffect(lifecycle, drawerVisible, watchingHome, homeState.activeServerId, watch) {
            if (drawerVisible || watchingHome) {
                lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                    if (drawerVisible) homeViewModel.reloadIfIdle()
                    while (true) {
                        kotlinx.coroutines.delay(if (watch) 15_000L else 30_000L)
                        if (watch) homeViewModel.reloadIfIdle() else homeViewModel.checkCalendar()
                    }
                }
            }
        }
        val wideDrawerOffset = wideDrawerState.currentOffset
        val wideDrawerVisibleWidth = if (wideDrawerOffset.isNaN()) {
            if (wideDrawerState.isOpen) AppNavigationDrawerWidth else 0.dp
        } else {
            with(density) {
                val drawerWidthPx = AppNavigationDrawerWidth.toPx()
                (drawerWidthPx + wideDrawerOffset)
                    .coerceIn(0f, drawerWidthPx)
                    .toDp()
            }
        }

        fun dismissModalDrawer() {
            if (!isWideLayout) scope.launch { drawerState.close() }
        }

        fun toggleDrawer() {
            scope.launch {
                if (drawerState.isOpen) drawerState.close() else drawerState.open()
            }
        }

        LaunchedEffect(drawerState.targetValue) {
            if (drawerState.targetValue == DrawerValue.Open) {
                focusManager.clearFocus()
                keyboardController?.hide()
            }
        }

        val drawerContent: @Composable () -> Unit = {
            AppNavigationDrawer(
                loadTasks = repository::taskThreads,
                recoveryCount = repository::recoveryCount,
                serverAttention = { repository.threadAttention.value[it].orEmpty() },
                onOpenTask = { host, thread, pending ->
                    dismissModalDrawer()
                    if (homeState.activeServerId != host) homeViewModel.selectServer(host)
                    openConversation(host, thread, focusRequest = pending)
                },
                state = homeState,
                drawerVisible = drawerVisible,
                viewModel = homeViewModel,
                unavailable = unavailable,
                activeTarget = activeDrawerTarget,
                isWideLayout = isWideLayout,
                modifier = if (isWideLayout) Modifier.width(AppNavigationDrawerWidth) else Modifier,
                onNewConversation = {
                    dismissModalDrawer()
                    openNewTask(homeState.activeServerId)
                },
                onOpenConversation = { threadId ->
                    dismissModalDrawer()
                    homeState.activeServerId?.let { openConversation(it, threadId) }
                },
                onNewProjectTask = { cwd, projectId, draftId ->
                    dismissModalDrawer()
                    openNewTask(homeState.activeServerId, cwd, projectId, draftId)
                },
                onSelectServer = { serverId ->
                    dismissModalDrawer()
                    if (serverId != homeState.activeServerId) {
                        homeViewModel.selectServer(serverId)
                        repository.tasks.lastThread(serverId)?.let { openConversation(serverId, it) }
                            ?: openNewTask(serverId)
                    }
                },
                onEditServer = { serverId ->
                    dismissModalDrawer()
                    navController.navigate(ServerEditorRoute(serverId))
                },
                onRemoveServer = { serverId ->
                    homeViewModel.removeServer(serverId)
                    dismissModalDrawer()
                    openNewTask()
                },
                onAddServer = {
                    dismissModalDrawer()
                    navController.navigate(ServerEditorRoute())
                },
                onOpenSettings = { serverId ->
                    dismissModalDrawer()
                    navController.navigate(ServerHubRoute(serverId))
                },
            )
        }
        val content: @Composable () -> Unit = {
            NavHost(
                navController = navController,
                startDestination = NewTaskRoute(),
                modifier = Modifier.fillMaxSize(),
            ) {
                composable<NewTaskRoute> { entry ->
                    val route = entry.toRoute<NewTaskRoute>()
                    val editorServerId = homeState.activeServerId
                    val editorEndpoint = homeState.activeServer?.takeIf { it.id == editorServerId }?.webSocketUrl
                    val newTaskViewModel: NewTaskViewModel = viewModel(
                        key = "new-task:$editorServerId:$editorEndpoint",
                        factory = NewTaskViewModel.factory(
                            repository = repository,
                            draftRepository = draftRepository,
                            serverId = editorServerId,
                            initialDraftId = route.draftId.takeIf { route.serverId == editorServerId },
                            initialProjectId = route.projectId.takeIf { route.serverId == editorServerId },
                            initialCwd = route.cwd.takeIf { route.serverId == editorServerId },
                        ),
                    )
                    LaunchedEffect(newTaskViewModel) {
                        newTaskViewModel.events.collect { event ->
                            when (event) {
                                is NewTaskEvent.OpenConversation -> {
                                    replaceNewTaskWithConversation(event.serverId, event.threadId)
                                }
                            }
                        }
                    }
                    androidx.compose.runtime.key(newTaskViewModel) {
                        HomeScreen(
                            viewModel = homeViewModel,
                            noticeState = noticeState,
                            newTaskViewModel = newTaskViewModel,
                            quickPhraseViewModel = quickPhraseViewModel,
                            rateLimitsState = homeState.activeServerId?.let(rateLimitsStates::get) ?: RateLimitsUiState(),
                            navigationOpen = drawerVisible,
                            onToggleNavigation = ::toggleDrawer,
                            onOpenConversation = { threadId ->
                                homeState.activeServerId?.let { openConversation(it, threadId) }
                            },
                            onAddServer = { navController.navigate(ServerEditorRoute()) },
                            onRefreshRateLimits = {
                                homeState.activeServerId?.let(rateLimitsViewModel::refresh)
                            },
                            onConsumeRateLimitReset = { creditId ->
                                homeState.activeServerId?.let { serverId ->
                                    rateLimitsViewModel.consumeRateLimitReset(serverId, creditId)
                                }
                            },
                        )
                    }
                }
                composable<ServerEditorRoute> { entry ->
                    val route = entry.toRoute<ServerEditorRoute>()
                    val viewModel: ServerEditorViewModel = viewModel(
                        key = "server-editor:${route.serverId.orEmpty()}",
                        factory = ServerEditorViewModel.factory(repository, route.serverId),
                    )
                    ServerEditorScreen(
                        viewModel = viewModel,
                        noticeState = noticeState,
                        onBack = navController::popBackStack,
                        onSaved = {
                            navController.popBackStack()
                            if (route.serverId == null) openNewTask()
                        },
                        onManageProxies = { navController.navigate(ProxyListRoute) },
                    )
                }
                composable<ProxyListRoute> {
                    val viewModel: ProxyListViewModel = viewModel(
                        key = "proxy-list",
                        factory = ProxyListViewModel.factory(repository),
                    )
                    ProxyListScreen(
                        viewModel = viewModel,
                        noticeState = noticeState,
                        onBack = navController::popBackStack,
                        onAdd = { navController.navigate(ProxyEditorRoute()) },
                        onEdit = { proxyId -> navController.navigate(ProxyEditorRoute(proxyId)) },
                    )
                }
                composable<ProxyEditorRoute> { entry ->
                    val route = entry.toRoute<ProxyEditorRoute>()
                    val viewModel: ProxyEditorViewModel = viewModel(
                        key = "proxy-editor:${route.proxyId.orEmpty()}",
                        factory = ProxyEditorViewModel.factory(repository, route.proxyId),
                    )
                    ProxyEditorScreen(
                        viewModel = viewModel,
                        noticeState = noticeState,
                        onBack = navController::popBackStack,
                    )
                }
                composable<ChatRoute> { entry ->
                    val route = entry.toRoute<ChatRoute>()
                    val viewModel: ChatViewModel = viewModel(
                        key = "chat:${route.serverId}:${route.threadId}",
                        factory = ChatViewModel.factory(
                            repository,
                            draftRepository,
                            queueWithdrawalCoordinator,
                            route.serverId,
                            route.threadId,
                        ),
                    )
                    val imageLoader = remember(viewModel) { ChatImageLoader(viewModel::readRemoteFilePreview) }
                    val engine = homeState.servers.find { it.id == route.serverId }?.engine
                    CompositionLocalProvider(
                        LocalChatImageLoader provides imageLoader,
                        LocalEngine provides (engine?.capabilities ?: com.tapmyagent.android.domain.EngineCapabilities()),
                    ) {
                        ChatScreen(
                            targetTurn = route.turn, targetItem = route.item,
                            contentVisible = isWideLayout || !drawerVisible,
                            viewModel = viewModel,
                            noticeState = noticeState,
                            quickPhraseViewModel = quickPhraseViewModel,
                            initialAnnouncement = route.announcement,
                            focusRequest = route.focusRequest,
                            rateLimitsState = rateLimitsStates[route.serverId] ?: RateLimitsUiState(),
                            navigationAttention = navigationAttention(
                                attentionByThread = homeState.threadAttention,
                                currentThreadId = route.threadId,
                            ),
                            navigationOpen = drawerVisible,
                            onToggleNavigation = ::toggleDrawer,
                            onNewTask = { cwd -> openNewTask(route.serverId, cwd) },
                            onReconnect = { homeViewModel.reconnectServer(route.serverId) },
                            onOpenConversation = { threadId, announcement ->
                                openConversation(route.serverId, threadId, announcement)
                            },
                            onOpenRelatedConversation = { threadId ->
                                if (threadId != route.threadId) {
                                    val previous = navController.previousBackStackEntry?.arguments
                                    if (previous?.getString("serverId") == route.serverId &&
                                        previous.getString("threadId") == threadId
                                    ) {
                                        navController.popBackStack()
                                    } else {
                                        navController.navigate(ChatRoute(route.serverId, threadId)) {
                                            launchSingleTop = true
                                        }
                                    }
                                }
                            },
                            onRefreshRateLimits = { rateLimitsViewModel.refresh(route.serverId) },
                            onConsumeRateLimitReset = { creditId ->
                                rateLimitsViewModel.consumeRateLimitReset(route.serverId, creditId)
                            },
                        )
                    }
                }
                composable<ServerHubRoute> { entry ->
                    val route = entry.toRoute<ServerHubRoute>()
                    val viewModel: ServerHubViewModel = viewModel(
                        key = "hub:${route.serverId}:${route.cwd.orEmpty()}",
                        factory = ServerHubViewModel.factory(repository, route.serverId, route.cwd),
                    )
                    ServerHubScreen(
                        viewModel = viewModel,
                        noticeState = noticeState,
                        onBack = navController::popBackStack,
                    )
                }
            }
        }

        if (isWideLayout) {
            DismissibleNavigationDrawer(
                drawerState = drawerState,
                drawerContent = drawerContent,
                content = {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(end = wideDrawerVisibleWidth),
                    ) {
                        content()
                    }
                },
            )
        } else {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = drawerContent,
                content = {
                    CompositionLocalProvider(LocalPageNoticesVisible provides !drawerVisible) {
                        content()
                    }
                },
            )
            FloatingNoticeHost(
                state = noticeState,
                visible = drawerVisible,
                modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().widthIn(max = NoticeMaxWidth),
            )
        }
    }
}
