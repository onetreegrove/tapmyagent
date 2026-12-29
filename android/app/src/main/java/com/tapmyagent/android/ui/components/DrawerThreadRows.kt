@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.tapmyagent.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Circle
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.ActivityGroup
import com.tapmyagent.android.domain.ActivityProject
import com.tapmyagent.android.domain.DraftSummary
import com.tapmyagent.android.domain.DraftTarget
import com.tapmyagent.android.domain.ThreadAttention
import com.tapmyagent.android.domain.ThreadRuntimeStatus
import com.tapmyagent.android.domain.ThreadSummary
import com.tapmyagent.android.domain.projectName
import com.tapmyagent.android.ui.theme.statusColors

@Composable
internal fun ActivityGroupHeader(
    group: ActivityGroup,
    canCreate: Boolean,
    expanded: Boolean,
    active: Boolean,
    onToggle: () -> Unit,
    onNewTask: () -> Unit,
) {
    val project = group as? ActivityProject
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .clickable(onClickLabel = if (expanded) "收起分组" else "展开分组", onClick = onToggle)
            .padding(start = 8.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = if (expanded) "已展开" else "已收起",
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (project != null) Icon(
            Icons.Rounded.Folder,
            contentDescription = null,
            modifier = Modifier.padding(horizontal = 8.dp),
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.weight(1f).padding(start = if (project == null) 8.dp else 0.dp)) {
            Text(
                group.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            if (project != null && project.folders.isNotEmpty()) Text(
                project.folders.joinToString(" · "),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(group.count.toString(), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        if (canCreate) IconButton(onClick = onNewTask) {
            Icon(
                Icons.Rounded.Add,
                contentDescription = "在「${group.name}」中新建会话",
            )
        }
    }
}

internal fun threadDraftsById(
    drafts: List<DraftSummary>,
): Map<String, DraftSummary> = buildMap {
    drafts.forEach { draft ->
        val threadId = (draft.key.target as? DraftTarget.Thread)?.id ?: return@forEach
        put(threadId, draft)
    }
}

// Membership comes from the entire catalog. A collapsed or unpaged thread stays in its group.
internal fun unlistedThreadDrafts(
    missingIds: Set<String>,
    drafts: List<DraftSummary>,
): List<DraftSummary> = drafts.filter { (it.key.target as? DraftTarget.Thread)?.id in missingIds }

internal fun isThreadSelected(
    serverId: String,
    threadId: String,
    activeTarget: DrawerActiveTarget?,
): Boolean = activeTarget is DrawerActiveTarget.Thread &&
    activeTarget.serverId == serverId &&
    activeTarget.threadId == threadId

@Composable
internal fun DrawerDraftThreadItem(
    draft: DraftSummary,
    attention: ThreadAttention?,
    selected: Boolean,
    onClick: () -> Unit,
    onMenu: () -> Unit,
) {
    DrawerConversationItem(
        title = draft.contextTitle,
        subtitle = buildList {
            draft.cwd.takeIf(String::isNotBlank)?.let { add(projectName(it)) }
            draft.preview.takeIf(String::isNotBlank)?.let { add("草稿：$it") }
            add(relativeTime(draft.updatedAtMillis / 1_000))
        }.joinToString(" · "),
        selected = selected,
        nested = false,
        onClick = onClick,
        onLongClickLabel = "会话操作",
        onLongClick = onMenu,
        leadingContent = {
            Icon(
                Icons.Rounded.EditNote,
                contentDescription = "有未发送草稿",
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = { ThreadStatusIndicator(attention) },
    )
}

@Composable
internal fun DrawerThreadItem(
    thread: ThreadSummary,
    draft: DraftSummary? = null,
    attention: ThreadAttention?,
    selected: Boolean,
    showProject: Boolean,
    query: String = "",
    onClick: () -> Unit,
    onMenu: () -> Unit,
) {
    val effectiveAttention = effectiveThreadAttention(thread, attention)
    DrawerConversationItem(
        title = thread.title, query = query,
        subtitle = buildString {
            if (!draft?.preview.isNullOrBlank()) append("草稿 · " + draft.preview + "  ")
            if (showProject) {
                append(thread.projectName ?: projectName(thread.cwd))
                append(" · ")
            }
            append(relativeTime(thread.recencyAt ?: thread.updatedAt))
            if (draft == null && thread.preview.isNotBlank() && thread.preview != thread.title) {
                append(" · ")
                append(thread.preview.lineSequence().first())
            }
        },
        selected = selected,
        nested = !showProject,
        onClick = onClick,
        onLongClickLabel = "会话操作",
        onLongClick = onMenu,
        leadingContent = draft?.let {
            {
                Icon(
                    Icons.Rounded.EditNote,
                    contentDescription = "有未发送草稿",
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = { ThreadStatusIndicator(effectiveAttention) },
    )
}

internal fun effectiveThreadAttention(
    thread: ThreadSummary,
    attention: ThreadAttention?,
): ThreadAttention? = if (thread.activeFlags.isNotEmpty()) ThreadAttention.NEEDS_INPUT
else attention ?: when (thread.status) {
    ThreadRuntimeStatus.ACTIVE -> ThreadAttention.RUNNING
    ThreadRuntimeStatus.SYSTEM_ERROR -> ThreadAttention.FAILED
    else -> null
}

@Composable
private fun ThreadStatusIndicator(attention: ThreadAttention?) {
    val label = when (attention) {
        ThreadAttention.RUNNING -> "运行中"
        ThreadAttention.NEEDS_INPUT -> "待处理"
        ThreadAttention.READY -> "可审阅"
        ThreadAttention.FAILED -> "失败"
        null -> null
    }
    val modifier = if (label == null) {
        Modifier.size(32.dp)
    } else {
        Modifier.size(32.dp).semantics { contentDescription = label }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when (attention) {
            ThreadAttention.RUNNING -> CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = MaterialTheme.colorScheme.onSurface,
                strokeWidth = 2.dp,
            )

            ThreadAttention.NEEDS_INPUT -> Icon(
                imageVector = Icons.Rounded.PriorityHigh,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.statusColors.warning,
            )

            ThreadAttention.READY -> Icon(
                imageVector = Icons.Rounded.Circle,
                contentDescription = null,
                modifier = Modifier.size(10.dp),
                tint = MaterialTheme.statusColors.info,
            )

            ThreadAttention.FAILED -> Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.error,
            )

            null -> Unit
        }
    }
}

@Composable
internal fun DrawerSectionTitle(
    text: String,
    refreshEnabled: Boolean = false,
    onRefresh: (() -> Unit)? = null,
) {
    if (onRefresh == null) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            IconButton(onClick = onRefresh, enabled = refreshEnabled) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新会话列表")
            }
        }
    }
}

@Composable
internal fun DrawerEmptyMessage(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 28.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ThreadActionsDialog(
    limitedRuntime: Boolean,
    threadId: String,
    title: String,
    archived: Boolean,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    onFork: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    onDiscardDraft: (() -> Unit)? = null,
    shortcuts: @Composable () -> Unit = {},
) {
    var name by rememberSaveable(threadId) { mutableStateOf(title) }
    var confirmDelete by rememberSaveable(threadId) { mutableStateOf(false) }
    var confirmDiscardDraft by rememberSaveable(threadId) { mutableStateOf(false) }

    if (confirmDiscardDraft) {
        AlertDialog(
            onDismissRequest = { confirmDiscardDraft = false },
            title = { Text("放弃草稿？") },
            text = { Text("草稿内容将被删除，会话本身会保留") },
            confirmButton = {
                TextButton(onClick = requireNotNull(onDiscardDraft)) {
                    Text("放弃草稿", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscardDraft = false }) { Text("取消") }
            },
        )
    } else if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("永久删除会话") },
            text = { Text("确定删除“$title”吗？删除后无法恢复") },
            confirmButton = {
                TextButton(onClick = onDelete) {
                    Text("永久删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("会话操作") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    shortcuts()
                    if (limitedRuntime) Text(title) else OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("名称") },
                        singleLine = true,
                    )
                    if (!limitedRuntime) Button(
                        onClick = { onRename(name) },
                        enabled = name.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("保存名称")
                    }
                    if (!limitedRuntime) OutlinedButton(onClick = onFork, modifier = Modifier.fillMaxWidth()) {
                        Text("分叉会话")
                    }
                    if (!limitedRuntime) OutlinedButton(onClick = onArchive, modifier = Modifier.fillMaxWidth()) {
                        Text(if (archived) "恢复归档" else "归档")
                    }
                    if (onDiscardDraft != null) {
                        TextButton(
                            onClick = { confirmDiscardDraft = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("放弃草稿", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (!limitedRuntime) TextButton(
                        onClick = { confirmDelete = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("永久删除", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        )
    }
}
