package com.tapmyagent.android.ui.screens.chat

import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.flow.first

// Only Markdown blocks composed for the opening viewport participate. A block
// leaving composition releases its slot even when its parse was cancelled.
internal class ChatOpeningPage {
    private var pending by mutableIntStateOf(0)
    var needsMeasurement = false
        private set

    fun startMarkdown() {
        pending++
        needsMeasurement = true
    }

    fun finishMarkdown() {
        pending--
    }

    suspend fun awaitMarkdown() {
        snapshotFlow { pending }.first { it == 0 }
        needsMeasurement = false
    }
}

internal val LocalChatOpeningPage = compositionLocalOf<ChatOpeningPage?> { null }

internal class ChatPagingController(
    val openingPage: ChatOpeningPage?,
    val listState: LazyListState,
    val userScrollConnection: NestedScrollConnection,
    val showReturnToOutput: Boolean,
    private val prepareSubmission: () -> Unit,
    private val requestCurrentOutput: () -> Unit,
    val stopFollowing: () -> Unit,
) {
    fun onSubmission() {
        prepareSubmission()
    }

    fun returnToOutput() {
        requestCurrentOutput()
    }

    suspend fun locateItem(index: Int) {
        stopFollowing()
        listState.scrollToItem(index)
    }
}

@Composable
internal fun rememberChatPagingController(
    serverId: String?,
    conversationId: String?,
    isRunning: Boolean,
    rowCount: Int,
    hasHistoryPaging: Boolean,
    maxAnimatedStepPx: Int,
    initialPosition: Pair<Int, Int>? = null,
): ChatPagingController = key(serverId, conversationId, rowCount > 0) {
    // Loading and empty snapshots must not seed a populated list at index zero.
    // Later appends and history prepends keep the same state and reading anchor.
    val liveEdgeIndex = chatLiveEdgeIndex(rowCount, hasHistoryPaging)
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialPosition?.first ?: liveEdgeIndex,
        initialFirstVisibleItemScrollOffset = initialPosition?.second ?: 0,
    )
    var autoFollow by remember { mutableStateOf(initialPosition == null) }
    val openingPage = remember { ChatOpeningPage() }
    var initialListPositioned by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var returnRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(initialListPositioned, liveEdgeIndex) {
        if (initialListPositioned) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo }.first {
            it.totalItemsCount == liveEdgeIndex + 1 && it.viewportSize.height > 0
        }
        // The parser can finish before the text is measured. Anchor the next
        // measure at the end and wait for its result, not a fixed frame delay.
        if (autoFollow && (openingPage.needsMeasurement || listState.canScrollForward)) {
            do {
                openingPage.awaitMarkdown()
                val previous = listState.layoutInfo
                listState.requestScrollToItem(liveEdgeIndex)
                snapshotFlow { listState.layoutInfo }.first { it !== previous }
            } while (openingPage.needsMeasurement)
        }
        initialListPositioned = true
    }
    // A gesture detaches the reader. Only a new drag to the bottom or an
    // explicit request reattaches it, never a completion or a Markdown reflow.
    LaunchedEffect(listState, manual) {
        if (!manual) return@LaunchedEffect
        snapshotFlow { listState.isScrollInProgress }.first { !it }
        manual = false
        autoFollow = !listState.canScrollForward
    }
    LaunchedEffect(listState, returnRequest) {
        if (returnRequest == 0) return@LaunchedEffect
        if (returnMotion(listState.firstVisibleItemIndex, liveEdgeIndex) == OutputMotion.JUMP) listState.scrollToItem(liveEdgeIndex)
        else listState.animateScrollToItem(liveEdgeIndex)
        autoFollow = true
    }
    LaunchedEffect(listState, autoFollow, initialListPositioned, liveEdgeIndex, isRunning) {
        if (!initialListPositioned || !autoFollow) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo }.collect { layout ->
            if (layout.totalItemsCount != liveEdgeIndex + 1) return@collect
            val end = layout.visibleItemsInfo.lastOrNull { it.index == liveEdgeIndex }
            val distance = end?.let { it.offset + it.size - (layout.viewportEndOffset - layout.afterContentPadding) }
            when (followMotion(autoFollow, listState.canScrollForward, isRunning, distance, maxAnimatedStepPx)) {
                OutputMotion.NONE -> Unit
                OutputMotion.ANIMATE -> listState.animateScrollBy(requireNotNull(distance).toFloat(), tween(70))
                OutputMotion.JUMP -> listState.scrollToItem(liveEdgeIndex)
            }
        }
    }
    val connection = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                    autoFollow = false
                    manual = true
                }
                return Offset.Zero
            }
        }
    }
    ChatPagingController(
        openingPage = openingPage.takeUnless { initialListPositioned },
        listState = listState,
        userScrollConnection = connection,
        showReturnToOutput = !autoFollow && !manual,
        prepareSubmission = { if (!autoFollow) returnRequest++ },
        requestCurrentOutput = { returnRequest++ },
        stopFollowing = { manual = false; autoFollow = false },
    )
}
