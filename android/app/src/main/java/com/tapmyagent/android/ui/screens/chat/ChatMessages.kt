@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.LocalImageWidth
import com.mikepenz.markdown.compose.LocalMarkdownColors
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownPadding
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCode
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.ImageWidth
import com.mikepenz.markdown.model.State as MarkdownParseState
import com.mikepenz.markdown.model.rememberMarkdownState
import com.tapmyagent.android.domain.ActivityStatus
import com.tapmyagent.android.domain.AgentMessagePhase
import com.tapmyagent.android.domain.ConversationItem
import com.tapmyagent.android.domain.isAsyncQuestion
import dev.snipme.highlights.model.SyntaxLanguage
import kotlin.math.max
import kotlinx.coroutines.launch

private fun chatMarkdownComponents(
    onRunShellCommand: (suspend (String) -> Boolean)?,
    shellCommandDisabled: Boolean,
    imageTransformer: ChatMarkdownImageTransformer,
    onPreviewImage: (ChatImageSource) -> Unit,
): MarkdownComponents = markdownComponents(
    image = { ChatMarkdownBlockImage(it, imageTransformer, onPreviewImage) },
    inlineImage = { ChatMarkdownInlineImage(it, imageTransformer, onPreviewImage) },
    codeBlock = { model ->
        MarkdownCodeBlock(model.content, model.node, model.typography.code) { source, _, style ->
            if (source.count { it == '\n' } >= 12) CodeTextSurface(androidx.compose.ui.text.AnnotatedString(source), "代码")
            else PlainMarkdownCode(source, style)
        }
    },
    codeFence = { model ->
        ChatMarkdownCodeFence(model, shellCommandDisabled, onRunShellCommand)
    },
    table = { model -> ChatMarkdownTable(model) },
)

@Composable
internal fun ConversationItemView(
    item: ConversationItem,
    imageLoader: ChatImageLoader,
    onPreviewImage: (ChatImageSource) -> Unit,
    serverName: String,
    cwd: String,
    onOpenRemoteFile: (RemoteFileTarget) -> Unit,
    onLinkError: (String) -> Unit,
    shellCommandDisabled: Boolean,
    onRunShellCommand: suspend (String) -> Boolean,
    asyncReplyEnabled: Boolean,
    onAsyncReply: suspend (String) -> Boolean,
) {
    when (item) {
        is ConversationItem.UserMessage -> UserMessage(item, imageLoader, onPreviewImage)
        is ConversationItem.UserShellCommand -> UserShellCommand(item, serverName)
        is ConversationItem.AgentMessage -> AgentMessage(
            item = item,
            cwd = cwd,
            onOpenRemoteFile = onOpenRemoteFile,
            onLinkError = onLinkError,
            shellCommandDisabled = shellCommandDisabled,
            onRunShellCommand = onRunShellCommand,
            asyncReplyEnabled = asyncReplyEnabled,
            onAsyncReply = onAsyncReply,
        )
        else -> error("处理过程条目应在详情面板展示")
    }
}

@Composable
private fun UserShellCommand(
    item: ConversationItem.UserShellCommand,
    serverName: String,
) {
    val statusColor = when (item.status) {
        ActivityStatus.FAILED,
        ActivityStatus.DECLINED,
        -> MaterialTheme.colorScheme.error

        ActivityStatus.IN_PROGRESS,
        ActivityStatus.COMPLETED,
        ActivityStatus.INTERRUPTED,
        -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.Terminal,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = statusColor,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "用户 Shell",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    color = statusColor,
                )
                if (item.status == ActivityStatus.IN_PROGRESS) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = statusColor, strokeWidth = 2.dp)
                } else {
                    Text(
                        when (item.status) {
                            ActivityStatus.COMPLETED -> "已完成"
                            ActivityStatus.FAILED -> "失败"
                            ActivityStatus.DECLINED -> "已取消"
                            ActivityStatus.INTERRUPTED -> "已中断"
                            ActivityStatus.IN_PROGRESS -> error("已处理进行中状态")
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                    )
                }
            }
            ShellCommandBlock(item.command)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$serverName · ${item.cwd}",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                CopyTextIconButton(item.cwd, "复制工作目录")
            }
            if (item.output.isNotBlank()) {
                TerminalOutputBlock(item.output)
            } else if (item.status == ActivityStatus.IN_PROGRESS) {
                Text(
                    "等待命令输出…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val result = listOfNotNull(
                item.exitCode?.let { "退出码 $it" },
                item.durationMillis?.let(::formatShellDuration),
            ).joinToString(" · ")
            if (result.isNotEmpty()) {
                Text(
                    result,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
            }
        }
    }
}

internal fun formatShellDuration(durationMillis: Long): String = when {
    durationMillis < 1_000L -> "小于 1 秒"
    durationMillis % 1_000L < 100L -> "${durationMillis / 1_000L} 秒"
    else -> "${durationMillis / 1_000L}.${durationMillis % 1_000L / 100L} 秒"
}

@Composable
private fun AgentMessage(
    item: ConversationItem.AgentMessage,
    cwd: String,
    onOpenRemoteFile: (RemoteFileTarget) -> Unit,
    onLinkError: (String) -> Unit,
    shellCommandDisabled: Boolean,
    onRunShellCommand: suspend (String) -> Boolean,
    asyncReplyEnabled: Boolean,
    onAsyncReply: suspend (String) -> Boolean,
) {
    Column(Modifier.fillMaxWidth()) {
        if (item.isAsyncQuestion) {
            AsyncQuestionMessage(item, asyncReplyEnabled, onAsyncReply)
        } else SelectionContainer {
            ChatMarkdown(
                content = item.text.ifEmpty { "…" },
                cwd = cwd,
                onOpenRemoteFile = onOpenRemoteFile,
                onLinkError = onLinkError,
                onRunShellCommand = if (!com.tapmyagent.android.ui.LocalEngine.current.runtimeTools) null else onRunShellCommand.takeIf {
                    item.phase == AgentMessagePhase.FINAL_ANSWER
                },
                shellCommandDisabled = shellCommandDisabled,
            )
        }
    }
}

@Composable
internal fun ChatMarkdown(
    content: String,
    cwd: String,
    onOpenRemoteFile: (RemoteFileTarget) -> Unit,
    onLinkError: (String) -> Unit,
    onRunShellCommand: (suspend (String) -> Boolean)? = null,
    shellCommandDisabled: Boolean = false,
) {
    val markdownState = rememberMarkdownState(content = content, retainState = true)
    val openingPage = LocalChatOpeningPage.current
    if (openingPage != null && markdownState.state.collectAsState().value is MarkdownParseState.Loading) {
        DisposableEffect(openingPage) {
            openingPage.startMarkdown()
            onDispose { openingPage.finishMarkdown() }
        }
    }
    val imageLoader = LocalChatImageLoader.current
    val imageTransformer = remember(imageLoader, cwd) { ChatMarkdownImageTransformer(imageLoader, cwd) }
    var imagePreviewSource by remember(imageLoader, cwd) { mutableStateOf<ChatImageSource?>(null) }
    val externalUriHandler = LocalUriHandler.current
    var pendingExternalUri by remember { mutableStateOf<String?>(null) }
    val currentOpenRemoteFile by rememberUpdatedState(onOpenRemoteFile)
    val currentLinkError by rememberUpdatedState(onLinkError)
    val components = remember(onRunShellCommand, shellCommandDisabled, imageTransformer) {
        chatMarkdownComponents(onRunShellCommand, shellCommandDisabled, imageTransformer) { imagePreviewSource = it }
    }
    val uriHandler = remember(cwd, externalUriHandler) {
        object : UriHandler {
            override fun openUri(uri: String) {
                when (val destination = resolveChatLink(uri, cwd)) {
                    is ChatLinkDestination.RemoteFile -> currentOpenRemoteFile(destination.target)
                    is ChatLinkDestination.External -> pendingExternalUri = destination.uri

                    is ChatLinkDestination.Invalid -> currentLinkError(destination.message)
                }
            }
        }
    }
    CompositionLocalProvider(
        LocalUriHandler provides uriHandler,
        LocalImageWidth provides ImageWidth.MAX_WIDTH,
    ) {
        Markdown(
            markdownState = markdownState,
            typography = chatMarkdownTypography(),
            colors = chatMarkdownColors(),
            padding = chatMarkdownPadding(),
            dimens = chatMarkdownDimens(),
            imageTransformer = imageTransformer,
            components = components,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    imagePreviewSource?.let { source ->
        ChatImagePreviewDialog(
            source = source,
            imageLoader = imageLoader,
            onDismiss = { imagePreviewSource = null },
        )
    }
    pendingExternalUri?.let { uri ->
        ExternalLinkConfirmationDialog(
            uri = uri,
            onDismiss = { pendingExternalUri = null },
            onConfirm = {
                pendingExternalUri = null
                runCatching { externalUriHandler.openUri(uri) }
                    .onFailure { error -> currentLinkError(error.message ?: "无法打开链接") }
            },
        )
    }
}

@Composable
private fun PlainMarkdownCode(source: String, style: TextStyle) {
    Text(
        text = source,
        style = style,
        color = LocalMarkdownColors.current.text,
        modifier = Modifier.fillMaxWidth()
            .background(
                LocalMarkdownColors.current.codeBackground,
                RoundedCornerShape(LocalMarkdownDimens.current.codeBackgroundCornerSize),
            )
            .padding(LocalMarkdownPadding.current.codeBlock),
    )
}

internal fun chatCodeLanguage(language: String?): SyntaxLanguage? {
    val name = language?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() } ?: return null
    return SyntaxLanguage.getByName(name) ?: syntaxLanguageForFileName("code.$name")
}

@Composable
private fun ChatMarkdownCodeFence(
    model: MarkdownComponentModel,
    shellCommandDisabled: Boolean,
    onRunShellCommand: (suspend (String) -> Boolean)?,
) {
    MarkdownCodeFence(model.content, model.node, model.typography.code) { source, language, style ->
        var confirmationOpen by remember(source, language) { mutableStateOf(false) }
        var submitting by remember(source, language) { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        Column {
            if (onRunShellCommand != null && isExecutableShellCode(language, source)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = { confirmationOpen = true },
                        enabled = !shellCommandDisabled && !submitting,
                    ) {
                        if (submitting) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        }
                        Spacer(Modifier.width(4.dp))
                        Text(if (submitting) "执行中" else "执行")
                    }
                }
            }
            val syntax = chatCodeLanguage(language)
            if (source.count { it == '\n' } >= 12 || source.length > 2400) {
                CodeTextSurface(androidx.compose.ui.text.AnnotatedString(source), language?.ifBlank { "代码" } ?: "代码")
            } else if (syntax == null) {
                PlainMarkdownCode(source, style)
            } else {
                MarkdownHighlightedCode(source, syntax.name, style)
            }
        }
        if (confirmationOpen && onRunShellCommand != null) {
            AlertDialog(
                onDismissRequest = { confirmationOpen = false },
                title = { Text("确认执行这段 Shell 命令？") },
                text = { Text("命令将在服务端当前项目目录直接执行，不受 Codex 沙箱限制") },
                confirmButton = {
                    Button(
                        onClick = {
                            confirmationOpen = false
                            scope.launch {
                                submitting = true
                                try {
                                    onRunShellCommand(source)
                                } finally {
                                    submitting = false
                                }
                            }
                        },
                    ) {
                        Text("执行")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmationOpen = false }) {
                        Text("取消")
                    }
                },
            )
        }
    }
}

internal fun isExecutableShellCode(language: String?, source: String): Boolean =
    source.isNotBlank() &&
        language?.trim()?.substringBefore(' ')?.lowercase() in setOf("bash", "sh", "zsh")

@Composable
internal fun ExternalLinkConfirmationDialog(
    uri: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("打开外部链接？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("即将在浏览器或其他应用中打开以下地址，请确认协议和域名")
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    SelectionContainer {
                        Text(
                            text = uri,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 160.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = { Button(onClick = onConfirm) { Text("继续打开") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
