@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.tapmyagent.android.ui.components

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val DRAWER_SERVER_FOOTER_SETTLE_DURATION_MILLIS = 160

internal fun ScrollChromeState.afterDrawerUserScroll(
    deltaY: Float,
    hideDistance: Float,
): ScrollChromeState = afterUserScroll(
    hideDelta = -deltaY,
    hideDistance = hideDistance,
)

@Composable
internal fun CollapsibleDrawerServerFooter(
    resetKey: Any?,
    forceVisible: Boolean,
    footer: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.(PaddingValues) -> Unit,
) {
    var footerHeightPx by remember { mutableStateOf(0) }
    var scrollState by remember(resetKey) { mutableStateOf(ScrollChromeState()) }
    var settleJob by remember(resetKey) { mutableStateOf<Job?>(null) }
    val scrollScope = rememberCoroutineScope()
    val density = LocalDensity.current

    LaunchedEffect(forceVisible) {
        if (forceVisible) {
            settleJob?.cancel()
            settleJob = null
            scrollState = ScrollChromeState()
        }
    }
    LaunchedEffect(footerHeightPx) {
        val hideDistance = footerHeightPx.toFloat()
        scrollState = if (scrollState.fullyHidden) {
            scrollState.copy(offset = hideDistance)
        } else {
            scrollState.copy(offset = scrollState.offset.coerceAtMost(hideDistance))
        }
    }

    val scrollConnection = remember(resetKey, footerHeightPx) {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                    settleJob?.cancel()
                    settleJob = null
                    scrollState = scrollState.afterDrawerUserScroll(
                        deltaY = consumed.y,
                        hideDistance = footerHeightPx.toFloat(),
                    )
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val hideDistance = footerHeightPx.toFloat()
                val targetOffset = scrollState.settleTarget(hideDistance)
                val targetHidden = hideDistance > 0f && targetOffset == hideDistance
                scrollState = scrollState.copy(settledHidden = targetHidden)
                if (targetOffset != scrollState.offset) {
                    val initialOffset = scrollState.offset
                    settleJob?.cancel()
                    settleJob = scrollScope.launch {
                        animate(
                            initialValue = initialOffset,
                            targetValue = targetOffset,
                            animationSpec = tween(DRAWER_SERVER_FOOTER_SETTLE_DURATION_MILLIS),
                        ) { value, _ ->
                            scrollState = scrollState.copy(offset = value)
                        }
                        scrollState = if (targetOffset == 0f) {
                            ScrollChromeState()
                        } else {
                            ScrollChromeState(
                                fullyHidden = true,
                                offset = targetOffset,
                                settledHidden = true,
                            )
                        }
                    }
                }
                return Velocity.Zero
            }
        }
    }
    val footerHeight = with(density) { footerHeightPx.toDp() }
    val listContentPadding = PaddingValues(
        bottom = footerHeight.takeUnless { scrollState.fullyHidden } ?: 0.dp,
    )

    Box(modifier.clipToBounds().nestedScroll(scrollConnection)) {
        Column(Modifier.fillMaxSize()) {
            content(listContentPadding)
        }
        footer(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { footerHeightPx = it.height }
                .graphicsLayer { translationY = scrollState.offset },
        )
    }
}

@Composable
internal fun RefreshableDrawerList(
    state: LazyListState,
    isRefreshing: Boolean,
    enabled: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
    content: LazyListScope.() -> Unit,
) {
    if (enabled || isRefreshing) {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = modifier,
        ) {
            LazyColumn(
                state = state,
                modifier = Modifier.fillMaxSize(),
                contentPadding = contentPadding,
                content = content,
            )
        }
    } else {
        LazyColumn(
            state = state,
            modifier = modifier.fillMaxSize(),
            contentPadding = contentPadding,
            content = content,
        )
    }
}

@Composable
internal fun DrawerRecentHeader(
    desktop: Boolean,
    groupByProject: Boolean,
    refreshEnabled: Boolean,
    onNewConversation: () -> Unit,
    onSearch: () -> Unit,
    onGroupByProjectChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "最近会话",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = onNewConversation) {
            if (desktop) Icon(Icons.Rounded.Folder, contentDescription = "桌面项目")
            else Icon(Icons.Rounded.Add, contentDescription = "新建任务")
        }
        if (groupByProject) {
            IconButton(onClick = { onGroupByProjectChange(false) }) {
                Icon(Icons.Rounded.Folder, contentDescription = "关闭按项目分组")
            }
        }
        Box {
            IconButton(onClick = { menuExpanded = true }) {
                Icon(Icons.Rounded.MoreVert, contentDescription = "更多会话操作")
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text("搜索会话") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onSearch()
                    },
                )
                if (!groupByProject) {
                    DropdownMenuItem(
                        text = { Text("按项目分组") },
                        leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onGroupByProjectChange(true)
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("刷新会话列表") },
                    leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                    enabled = refreshEnabled,
                    onClick = {
                        menuExpanded = false
                        onRefresh()
                    },
                )
            }
        }
    }
}

@Composable
internal fun DrawerSearchHeader(
    limitedRuntime: Boolean,
    searchTerm: String,
    showArchived: Boolean,
    onSearch: (String) -> Unit,
    onShowArchived: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "退出搜索")
            }
            OutlinedTextField(
                value = searchTerm,
                onValueChange = onSearch,
                modifier = Modifier.weight(1f).focusRequester(focusRequester),
                placeholder = { Text("搜索会话") },
                trailingIcon = {
                    if (searchTerm.isNotBlank()) {
                        IconButton(onClick = { onSearch("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = "清除搜索")
                        }
                    }
                },
                singleLine = true,
                shape = MaterialTheme.shapes.large,
            )
        }
        if (!limitedRuntime) Row(
            modifier = Modifier.padding(start = 52.dp, top = 4.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = !showArchived,
                onClick = { if (showArchived) onShowArchived(false) },
                label = { Text("当前") },
            )
            FilterChip(
                selected = showArchived,
                onClick = { if (!showArchived) onShowArchived(true) },
                label = { Text("已归档") },
            )
        }
    }
}
