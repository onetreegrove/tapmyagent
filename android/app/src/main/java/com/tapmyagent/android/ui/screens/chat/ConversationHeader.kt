@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Circle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.PermissionLabel
import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.ThreadAttention
import com.tapmyagent.android.domain.projectName
import com.tapmyagent.android.ui.components.NavigationAttention
import com.tapmyagent.android.ui.components.ConnectionStatusButton
import com.tapmyagent.android.ui.ratelimits.RateLimitIndicator
import com.tapmyagent.android.ui.ratelimits.RateLimitsUiState
import com.tapmyagent.android.ui.theme.statusColors

private val ConversationHeaderItemMinHeight = 48.dp
private val ConversationHeaderVerticalPadding = 8.dp
private val ConversationHeaderExpandedActionsMinWidth = 400.dp

internal data class ConversationHeaderActions(
    val onNewTask: () -> Unit,
    val onRename: () -> Unit,
    val onFork: () -> Unit,
    val onOpenGoal: () -> Unit,
)

@Composable
internal fun ConversationFloatingHeader(
    modifier: Modifier = Modifier,
    limitedRuntime: Boolean = false,
    conversation: ConversationState?,
    newConversationTitle: String?,
    permission: PermissionLabel?,
    newConversationSubtitle: String?,
    rateLimitsState: RateLimitsUiState,
    connectionStatus: ConnectionStatus,
    onReconnect: () -> Unit,
    navigationAttention: NavigationAttention?,
    navigationOpen: Boolean,
    onToggleNavigation: () -> Unit,
    onOpenAttention: (String) -> Unit,
    actions: ConversationHeaderActions?,
    desktopQuota: Boolean = false,
    quotaModel: String? = null,
    onRefreshRateLimits: () -> Unit,
    onConsumeRateLimitReset: (String?) -> Unit,
    onDirectory: (() -> Unit)? = null,
    shadowElevation: Dp = 2.dp,
) {
    var actionsExpanded by remember { mutableStateOf(false) }
    var statisticsExpanded by remember(conversation?.threadId) { mutableStateOf(false) }
    val headerTitle = conversation?.title ?: newConversationTitle
    val headerSubtitle = conversation?.let {
        if (it.parentThreadId != null) {
            listOfNotNull("子代理", it.agentNickname, it.agentRole).joinToString(" · ")
        } else {
            it.serverName.substringAfterLast(" · ") + " · " + projectName(it.cwd)
        }
    } ?: newConversationSubtitle
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = ConversationHeaderVerticalPadding),
    ) {
        val showNewTaskShortcut = maxWidth >= ConversationHeaderExpandedActionsMinWidth
        if (headerTitle == null) {
            ConnectionStatusButton(
                status = connectionStatus,
                onReconnect = onReconnect,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
            Surface(
                onClick = onToggleNavigation,
                modifier = Modifier.size(ConversationHeaderItemMinHeight),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)),
                shadowElevation = shadowElevation,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    NavigationMenuIcon(navigationOpen)
                }
            }
        } else {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = ConversationHeaderItemMinHeight),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)),
                shadowElevation = shadowElevation,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onToggleNavigation,
                        modifier = Modifier.size(ConversationHeaderItemMinHeight),
                    ) {
                        NavigationMenuIcon(navigationOpen)
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable(
                                role = Role.Button,
                                onClickLabel = if (onDirectory != null) "会话目录与搜索" else null,
                                onClick = onDirectory ?: onToggleNavigation,
                            )
                            .heightIn(min = ConversationHeaderItemMinHeight)
                            .padding(end = 8.dp, top = 6.dp, bottom = 6.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                    ) {
                        Text(
                            headerTitle,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (permission != null) {
                                Text(
                                    permission.text,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (permission.danger) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                headerSubtitle.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    navigationAttention?.let { attention ->
                        NavigationAttentionButton(
                            attention = attention,
                            onClick = { onOpenAttention(attention.targetThreadId) },
                        )
                    }
                    ConnectionStatusButton(connectionStatus, onReconnect)
                    if (!limitedRuntime || desktopQuota) RateLimitIndicator(
                        state = rateLimitsState,
                        desktopQuota = desktopQuota,
                        model = quotaModel,
                        onRefresh = onRefreshRateLimits,
                        onConsumeResetCredit = onConsumeRateLimitReset,
                    )
                    if (actions != null && (limitedRuntime || showNewTaskShortcut)) {
                        IconButton(onClick = actions.onNewTask) {
                            if (limitedRuntime) Icon(Icons.Rounded.Folder, contentDescription = "桌面项目")
                            else Icon(Icons.Rounded.Add, contentDescription = "新建任务")
                        }
                    }
                    if (actions != null && !limitedRuntime) {
                        Box {
                            IconButton(onClick = { actionsExpanded = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "会话操作")
                            }
                            DropdownMenu(
                                expanded = actionsExpanded,
                                onDismissRequest = { actionsExpanded = false },
                            ) {
                                if (!showNewTaskShortcut) {
                                    ChatActionMenuItem(
                                        text = "新建任务",
                                        icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                                        onClick = {
                                            actionsExpanded = false
                                            actions.onNewTask()
                                        },
                                    )
                                }
                                if (!limitedRuntime && conversation?.lockedSnapshotAt == null) ChatActionMenuItem(
                                    text = "重命名",
                                    icon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                                    onClick = {
                                        actionsExpanded = false
                                        actions.onRename()
                                    },
                                )
                                if (!limitedRuntime) ChatActionMenuItem(
                                    text = "分叉会话",
                                    icon = { Icon(Icons.AutoMirrored.Rounded.CallSplit, contentDescription = null) },
                                    onClick = {
                                        actionsExpanded = false
                                        actions.onFork()
                                    },
                                )
                                if (!limitedRuntime && conversation?.isViewOnly != true) {
                                    ChatActionMenuItem(
                                        text = "目标管理",
                                        icon = { Icon(Icons.Rounded.Flag, contentDescription = null) },
                                        onClick = {
                                            actionsExpanded = false
                                            actions.onOpenGoal()
                                        },
                                    )
                                }
                                if (!limitedRuntime) ChatActionMenuItem(
                                    text = "对话统计",
                                    icon = { Icon(Icons.Rounded.BarChart, contentDescription = null) },
                                    onClick = {
                                        actionsExpanded = false
                                        statisticsExpanded = true
                                    },
                                )
                            }
                            if (statisticsExpanded) {
                                ConversationStatisticsPopup(
                                    usage = conversation?.tokenUsage,
                                    onDismiss = { statisticsExpanded = false },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavigationMenuIcon(
    navigationOpen: Boolean,
) {
    Icon(
        Icons.Rounded.Menu,
        contentDescription = if (navigationOpen) "收起导航" else "打开导航",
    )
}

@Composable
private fun NavigationAttentionButton(
    attention: NavigationAttention,
    onClick: () -> Unit,
) {
    val statusLabel = when (attention.targetAttention) {
        ThreadAttention.FAILED -> "失败"
        ThreadAttention.NEEDS_INPUT -> "待处理"
        ThreadAttention.READY -> "可审阅"
        ThreadAttention.RUNNING -> error("运行中的会话不应显示为待处理")
    }
    val statusColor = when (attention.targetAttention) {
        ThreadAttention.FAILED -> MaterialTheme.colorScheme.error
        ThreadAttention.NEEDS_INPUT -> MaterialTheme.statusColors.warning
        ThreadAttention.READY -> MaterialTheme.statusColors.info
        ThreadAttention.RUNNING -> error("运行中的会话不应显示为待处理")
    }
    val badgeContentColor = if (attention.targetAttention == ThreadAttention.FAILED) {
        MaterialTheme.colorScheme.onError
    } else {
        MaterialTheme.colorScheme.surface
    }
    IconButton(
        onClick = onClick,
        colors = IconButtonDefaults.iconButtonColors(contentColor = statusColor),
    ) {
        BadgedBox(
            badge = {
                Badge(
                    containerColor = statusColor,
                    contentColor = badgeContentColor,
                ) {
                    Text(if (attention.count > 99) "99+" else attention.count.toString())
                }
            },
        ) {
            Icon(
                imageVector = when (attention.targetAttention) {
                    ThreadAttention.FAILED -> Icons.Rounded.ErrorOutline
                    ThreadAttention.NEEDS_INPUT -> Icons.Rounded.PriorityHigh
                    ThreadAttention.READY -> Icons.Rounded.Circle
                    ThreadAttention.RUNNING -> error("运行中的会话不应显示为待处理")
                },
                contentDescription = "打开下一个${statusLabel}会话，共 ${attention.count} 个待处理会话",
                modifier = if (attention.targetAttention == ThreadAttention.READY) {
                    Modifier.size(12.dp)
                } else {
                    Modifier.size(24.dp)
                },
            )
        }
    }
}

@Composable
private fun ChatActionMenuItem(
    text: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(text) },
        onClick = onClick,
        leadingIcon = icon,
    )
}
