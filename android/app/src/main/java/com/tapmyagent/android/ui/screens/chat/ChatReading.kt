package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.ClipEntry
import android.content.ClipData
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.tapmyagent.android.domain.*
import com.tapmyagent.android.ui.components.highlighted
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal class ReadingTools {
    var directory by mutableStateOf(false)
    var query by mutableStateOf("")
    var selected by mutableStateOf<String?>(null)
    var menu by mutableStateOf<String?>(null)
    var previous by mutableStateOf<Pair<String, Int>?>(null)
    var unread by mutableStateOf<String?>(null)
    var newOutput by mutableStateOf(false)
    var pausedAt by mutableStateOf<Pair<String?, Int?>?>(null)
    var locating by mutableStateOf(false)
    var cancelLocate by mutableStateOf(false)
    var quote by mutableStateOf<String?>(null)
}

@Composable
internal fun ReadingEffects(
    tools: ReadingTools, vm: ChatViewModel, chat: ConversationState, rows: List<ConversationRow>,
    pager: ChatPagingController, paging: Boolean, live: Boolean, visible: Boolean,
    target: String?, item: String?,
) {
    val server = chat.serverId
    val thread = chat.threadId
    val list = pager.listState
    val start = if (paging) 1 else 0
    val history = chat.history
    val saved = remember(vm) { vm.tasks.anchor(server, thread) }
    var restored by remember(vm, target, item) { mutableStateOf(false) }
    val ready = pager.openingPage == null && rows.isNotEmpty()
    val attention by vm.attention.collectAsState()
    val result = attention[server]?.get(thread)
    val last = history.turns.lastOrNull()?.id
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentRows by rememberUpdatedState(rows)
    val offset by rememberUpdatedState(start)
    val following by rememberUpdatedState(!pager.showReturnToOutput)
    val latestText = ((rows.lastOrNull() as? ConversationRow.Item)?.item as? ConversationItem.AgentMessage)?.text?.length
    LaunchedEffect(ready, live, history.olderTurnsCursor, history.isLoadingOlderTurns, history.olderTurnsError, target, item, tools.cancelLocate) {
        if (!ready || restored) return@LaunchedEffect
        if (tools.cancelLocate) {
            tools.locating = false
            restored = true
            return@LaunchedEffect
        }
        if (!live && target != null) return@LaunchedEffect
        val index = findMessage(rows, target, item, saved)
        if (index >= 0) {
            pager.stopFollowing()
            list.scrollToItem(index + start, if (target != null) 0 else saved?.substringBefore(':')?.toIntOrNull() ?: 0)
            if (target != null) tools.selected = rows[index].key
        } else if (target != null || saved != null) {
            if (live && history.olderTurnsCursor != null && history.olderTurnsError == null) {
                tools.locating = true
                if (!history.isLoadingOlderTurns) vm.loadOlderTurns()
                return@LaunchedEffect
            }
            if (target != null) vm.reportInputError(IllegalStateException("未能定位原消息，请在会话目录中重试"))
        }
        tools.locating = false
        if (!live) return@LaunchedEffect
        restored = true
        if (result?.attention in setOf(ThreadAttention.READY, ThreadAttention.FAILED)) {
            val read = vm.tasks.lastRead(server, thread)
            val pos = history.turns.indexOfFirst { it.id == read }
            tools.unread = history.turns.getOrNull(pos + 1)?.takeIf { pos >= 0 }?.id ?: last
        }
    }
    LaunchedEffect(live, restored, list) {
        if (!restored && live) return@LaunchedEffect
        if (!live && (target != null || saved != null)) return@LaunchedEffect
        snapshotFlow {
            if (!list.canScrollForward && following) null
            else readingAnchor(currentRows, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, offset == 1)
        }.collectLatest { anchor ->
            delay(140)
            vm.tasks.anchor(server, thread, anchor)
        }
    }
    LaunchedEffect(visible, ready, restored, result, last, live, tools.directory, tools.menu, tools.locating, chat.isRunning, chat.needsSync) {
        if (!visible || !ready || !live || !restored || chat.needsSync || chat.isRunning ||
            tools.directory || tools.menu != null || tools.locating || last == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { !list.canScrollForward && !list.isScrollInProgress && list.layoutInfo.totalItemsCount > 0 }
                .collectLatest { bottom ->
                    if (bottom) {
                        delay(600)
                        if (vm.attention.value[server]?.get(thread) == result) {
                            vm.tasks.lastRead(server, thread, last)
                            vm.viewed()
                        }
                    }
                }
        }
    }
    LaunchedEffect(last, latestText, pager.showReturnToOutput, result) {
        val output = last to latestText
        when {
            !pager.showReturnToOutput -> {
                tools.pausedAt = null
                tools.newOutput = false
            }
            tools.pausedAt == null -> tools.pausedAt = output
            tools.pausedAt != output && (chat.isRunning || result?.attention == ThreadAttention.READY) ->
                tools.newOutput = true
        }
    }
    val scope = rememberCoroutineScope()
    if (tools.directory) ChatDirectory(tools, rows, chat, vm) { row ->
        tools.previous = currentRows.getOrNull(list.firstVisibleItemIndex - offset)?.let { it.key to list.firstVisibleItemScrollOffset }
        tools.selected = row.key
        tools.directory = false
        scope.launch { pager.locateItem(rows.indexOf(row) + start) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatDirectory(tools: ReadingTools, rows: List<ConversationRow>, chat: ConversationState,
                          vm: ChatViewModel, jump: (ConversationRow.Item) -> Unit) {
    val query = tools.query.trim()
    val results = remember(rows, query) {
        rows.filterIsInstance<ConversationRow.Item>().filter {
            if (query.isBlank()) it.item is ConversationItem.UserMessage
            else it.item.publicText()?.contains(query, true) == true
        }
    }
    val state = rememberLazyListState()
    var cursor by remember(query, results.size) { mutableIntStateOf(results.indexOfFirst { it.key == tools.selected }.coerceAtLeast(0)) }
    LaunchedEffect(cursor, query) { if (results.isNotEmpty()) state.scrollToItem(cursor) }
    ModalBottomSheet(onDismissRequest = { tools.directory = false }) {
        Column(Modifier.padding(horizontal = 16.dp).imePadding()) {
            OutlinedTextField(tools.query, { tools.query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("搜索已加载的提问和回复") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (query.isBlank()) "提问目录 · " + results.size else "匹配 " + results.size + " 条", Modifier.weight(1f))
                if (results.isNotEmpty()) {
                    TextButton({ cursor = (cursor - 1 + results.size) % results.size }) { Text("上一条") }
                    TextButton({ cursor = (cursor + 1) % results.size }) { Text("下一条") }
                }
            }
            if (chat.history.olderTurnsCursor != null) TextButton({
                if (chat.history.olderTurnsError != null) vm.retryOlderTurns() else vm.loadOlderTurns()
            }, enabled = !chat.history.isLoadingOlderTurns) { Text(if (chat.history.isLoadingOlderTurns) "加载中…" else "加载更早的对话") }
            LazyColumn(Modifier.heightIn(max = 450.dp), state = state) {
                itemsIndexed(results, key = { _, row -> row.key }) { i, row ->
                    val body = row.item.publicText().orEmpty()
                    val at = body.indexOf(query, ignoreCase = true).coerceAtLeast(0)
                    val snippet = body.drop((at - 32).coerceAtLeast(0)).take(260)
                    Text(highlighted((if (row.item is ConversationItem.UserMessage) "我  " else "回复  ") + snippet, query),
                        Modifier.fillMaxWidth().background(if (cursor == i) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surface).clickable { jump(row) }.padding(12.dp),
                        maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

internal fun readableText(source: String): String {
    // Preserve code literally, including powers, Markdown examples and shell substitutions.
    val heading = Regex("^#{1,6} +")
    val inline = Regex("`([^`]+)`|\\[([^]]+)]\\([^)]+\\)|\\*\\*(.+?)\\*\\*")
    var fence: String? = null
    return source.lineSequence().mapNotNull { line ->
        val content = line.trimStart()
        when {
            fence != null -> if (content.trimEnd() == fence) {
                fence = null
                null
            } else line
            content.startsWith("```") || content.startsWith("~~~") -> {
                fence = content.takeWhile { it == content.first() }
                null
            }
            else -> inline.replace(line.replaceFirst(heading, "")) { match ->
                match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            }
        }
    }.joinToString("\n").trimEnd()
}

internal fun activityLabel(turn: ConversationTurn?, desktop: ConversationState? = null): String {
    if (turn == null) return "处理过程"
    // Desktop history may still contain IN_PROGRESS rows after Stop or a turn change.
    // Show progress only for the running turn in the same snapshot as the live bar.
    val showProgress = desktop == null || (desktop.desktopTaskRunning && desktop.activeTurnId == turn.id)
    val commands = turn.items.count { it is ConversationItem.CommandExecution || it is ConversationItem.UserShellCommand }
    val files = turn.items.filterIsInstance<ConversationItem.FileChange>().flatMap { it.changes }.map { it.path }.distinct().size
    return listOfNotNull(when (turn.status) {
        ConversationTurnStatus.IN_PROGRESS -> if (showProgress) "处理中…" else "处理过程"
        ConversationTurnStatus.FAILED -> "处理失败"
        ConversationTurnStatus.INTERRUPTED -> "已停止"
        else -> "处理过程"
    }, if (commands > 0) "$commands 条命令" else null, if (files > 0) "$files 个文件" else null).joinToString(" · ")
}

@Composable
internal fun TurnMenu(tools: ReadingTools, turn: ConversationTurn, onQuote: ((String) -> Unit)?, onFork: (() -> Unit)?) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    fun copy(text: String) {
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("消息", text))) }
        tools.menu = null
    }
    Box {
        IconButton({ tools.menu = turn.id }, Modifier.size(40.dp)) { Icon(Icons.Rounded.MoreHoriz, "消息操作") }
        if (tools.menu != turn.id) return@Box
        val answer = turn.items.filterIsInstance<ConversationItem.AgentMessage>()
            .filter { it.phase != AgentMessagePhase.COMMENTARY || it.isAsyncQuestion }.joinToString("\n\n") { it.text }
        val question = turn.items.filterIsInstance<ConversationItem.UserMessage>().mapNotNull { it.publicText() }.joinToString("\n")
        val text = answer.ifBlank { question }
        DropdownMenu(true, { tools.menu = null }) {
            if (text.isNotBlank()) {
                DropdownMenuItem({ Text("复制纯文本") }, { copy(readableText(text)) })
                DropdownMenuItem({ Text("复制 Markdown") }, { copy(text) })
                if (onQuote != null) DropdownMenuItem({ Text("引用" + if (answer.isBlank()) "提问" else "回复") }, { onQuote(text); tools.menu = null })
                if (onQuote != null && question.isNotBlank() && answer.isNotBlank())
                    DropdownMenuItem({ Text("引用提问") }, { onQuote(question); tools.menu = null })
            }
            if (onFork != null) DropdownMenuItem({ Text("从这里继续") }, { tools.menu = null; onFork() })
            DropdownMenuItem({ Text("会话目录与搜索") }, { tools.menu = null; tools.directory = true })
        }
    }
}
