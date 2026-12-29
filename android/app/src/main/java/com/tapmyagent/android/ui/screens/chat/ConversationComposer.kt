@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import com.tapmyagent.android.domain.EngineCapabilities
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import com.tapmyagent.android.domain.DraftAttachment
import com.tapmyagent.android.domain.FeatureArea
import com.tapmyagent.android.domain.InputResourceLoadResult
import com.tapmyagent.android.util.runSuspendCatching
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.PlanStepStatus
import com.tapmyagent.android.domain.QuickPhrase
import com.tapmyagent.android.domain.ActiveTurnPlan
import com.tapmyagent.android.domain.TurnPlanStep
import com.tapmyagent.android.domain.UserInputPart
import com.tapmyagent.android.ui.components.MessageComposer
import com.tapmyagent.android.ui.components.MessageComposerAction
import com.tapmyagent.android.ui.components.MessageComposerActionButton
import com.tapmyagent.android.ui.components.QuickPhraseManagerDialog
import com.tapmyagent.android.ui.components.QuickPhraseMenuContent
import com.tapmyagent.android.ui.components.OptionChipRow
import com.tapmyagent.android.ui.theme.statusColors
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.max

private const val PLAN_STEP_PROGRESS_FADE_DURATION_MILLIS = 150

@Composable
internal fun ConversationComposer(
    limitedRuntime: Boolean = false,
    onDesktopSuggest: suspend (Char, String) -> List<String> = { _, _ -> emptyList() },
    imageLoader: ChatImageLoader,
    onPreviewImage: (ChatImageSource) -> Unit,
    draftKey: com.tapmyagent.android.domain.DraftKey,
    project: String,
    shellTarget: ShellCommandTarget?,
    permissionControl: @Composable () -> Unit,
    isRunning: Boolean,
    message: String,
    attachments: List<DraftAttachment>,
    modelLabel: String,
    quickPhrases: List<QuickPhrase>,
    isSending: Boolean,
    sendEnabled: Boolean,
    placeholder: String,
    capabilities: EngineCapabilities,
    onSearchProject: suspend (String) -> List<String>,
    commands: List<ComposerCommand>,
    onLoadResources: suspend (Char) -> InputResourceLoadResult,
    onAddQuickPhrase: (String) -> Unit,
    onUpdateQuickPhrase: (String, String) -> Unit,
    onDeleteQuickPhrase: (String) -> Unit,
    onMoveQuickPhraseUp: (String) -> Unit,
    onMoveQuickPhraseDown: (String) -> Unit,
    onMessageChange: (String) -> Unit,
    onAddAttachment: (UserInputPart, String?) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onInputError: (Throwable) -> Unit,
    onOpenOptions: () -> Unit,
    onCommand: (ComposerCommand) -> Unit,
    onSend: () -> Unit,
    onSendQuickPhrase: (String) -> Unit,
    onStop: (() -> Unit)?,
    onQueue: (() -> Unit)? = null,
    onPreparingAttachmentChange: (Boolean) -> Unit = {},
) {
    var dialog by remember { mutableStateOf<ComposerDialog?>(null) }
    var addMenuExpanded by remember { mutableStateOf(false) }
    var showQuickPhrases by remember { mutableStateOf(false) }
    var showQuickPhraseManager by remember { mutableStateOf(false) }
    var isAddingImage by remember { mutableStateOf(false) }
    val editor = com.tapmyagent.android.ui.components.rememberDraftEditor(draftKey, message)
    val composerValue = editor.value
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val composerScope = rememberCoroutineScope()
    fun attachImage(uri: android.net.Uri?) {
        if (uri != null) {
            composerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                onPreparingAttachmentChange(true)
                isAddingImage = true
                try {
                    runCatching { uri.toImageDataUrl(context) }
                        .onSuccess { onAddAttachment(UserInputPart.Image(it), uri.toString()) }
                        .onFailure(onInputError)
                } finally {
                    isAddingImage = false
                    onPreparingAttachmentChange(false)
                }
            }
        }
    }
    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri -> attachImage(uri) }
    val activeToken = if (limitedRuntime) com.tapmyagent.android.ui.projects.desktopToken(composerValue, capabilities)
    else composerValue.selection.takeIf { it.collapsed }?.let {
        activeComposerToken(composerValue.text, it.start)?.takeUnless { token ->
            (token.trigger == '$' && !capabilities.skills) ||
                (token.trigger == '@' && !capabilities.mentions) ||
                (shellTarget != null && isShellCommandInput(composerValue.text))
        }
    }
    val trigger = activeToken?.trigger?.takeIf { !isSending && (it == '@' || it == '$') }
    // Changing the query filters locally. Switching tokens or projects discards
    // the previous request and prevents a late result from replacing the new list.
    var attempt by remember(draftKey, trigger) { mutableIntStateOf(0) }
    var result by remember(draftKey, project, capabilities, trigger, attempt) { mutableStateOf<InputResourceLoadResult?>(null) }
    var failed by remember(draftKey, project, capabilities, trigger, attempt) { mutableStateOf(false) }
    LaunchedEffect(draftKey, project, capabilities, trigger, attempt) {
        if (trigger == null || limitedRuntime) return@LaunchedEffect
        runSuspendCatching { onLoadResources(trigger) }
            .onSuccess { result = it }
            .onFailure { failed = true }
    }
    val query = activeToken?.query?.takeIf {
        !isSending && if (limitedRuntime) activeToken.trigger == '/' || it.isNotBlank()
        else trigger == '@' && capabilities.files && project.isNotBlank() && it.isNotBlank()
    }
    var paths by remember(draftKey, project, trigger, query, attempt) { mutableStateOf<List<String>?>(null) }
    var searchFailed by remember(draftKey, project, trigger, query, attempt) { mutableStateOf(false) }
    LaunchedEffect(draftKey, project, trigger, query, attempt) {
        if (query == null) return@LaunchedEffect
        kotlinx.coroutines.delay(200)
        runSuspendCatching {
            if (limitedRuntime) onDesktopSuggest(requireNotNull(activeToken).trigger, query) else onSearchProject(query)
        }
            .onSuccess { paths = it }
            .onFailure { searchFailed = true }
    }
    val isLoadingResources = (query != null && paths == null && !searchFailed) || !limitedRuntime && trigger != null && result == null && !failed
    val paletteEntries = remember(activeToken, result, commands, paths) {
        paths.orEmpty().map {
            if (activeToken?.trigger == '/') ComposerPaletteEntry.SlashSkill(it) else ComposerPaletteEntry.ProjectPath(it)
        } +
            composerPaletteEntries(activeToken, result?.entries.orEmpty(), commands)
    }
    val hasInput = composerValue.text.isNotBlank() || attachments.isNotEmpty()
    val isShellMode = shellTarget != null && isShellCommandInput(composerValue.text)
    val shellCommand = shellCommandFromInput(composerValue.text)
    val shellBlockReason = shellCommandBlockReason(
        message = composerValue.text,
        attachmentCount = attachments.size,
        isRunning = isRunning,
    )
    fun enterShellMode(nextMessage: String) {
        val blockReason = shellModeEntryBlockReason(nextMessage, attachments.size)
        if (blockReason != null) {
            onInputError(IllegalArgumentException(blockReason))
            return
        }
        editor.edit(TextFieldValue("!", selection = TextRange(1)))
        onMessageChange("!")
        focusRequester.requestFocus()
        keyboardController?.show()
    }
    fun exitShellMode() {
        val nextMessage = messageAfterExitingShellMode(composerValue.text)
        editor.edit(TextFieldValue(nextMessage, selection = TextRange(nextMessage.length)))
        onMessageChange(nextMessage)
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 12.dp),
    ) {
        if (searchFailed) {
            TextButton(onClick = { attempt++ }) { Text("项目搜索失败，点击重试") }
        } else if (trigger != null && (failed || !result?.failed.isNullOrEmpty())) {
            val label = if (failed) "连接不可用" else result?.failed.orEmpty().joinToString("和") {
                when (it) {
                    FeatureArea.APPS -> "应用"
                    FeatureArea.PLUGINS -> "插件"
                    else -> "技能"
                }
            } + "加载失败"
            TextButton(onClick = { attempt++ }) { Text("$label，点击重试") }
        } else if (trigger != null && !isLoadingResources && paletteEntries.isEmpty() && activeToken.query.isBlank()) {
            Text(when {
                trigger == '$' -> "暂无可用技能"
                (capabilities.files || capabilities.pathSuggestions) && project.isNotBlank() -> "输入文件或目录名搜索项目"
                else -> "暂无可用的应用或插件"
            },
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(8.dp))
        }
        if (!isSending && activeToken != null && (paletteEntries.isNotEmpty() || isLoadingResources)) {
            ComposerPalette(
                entries = paletteEntries,
                isLoading = isLoadingResources,
                onSelect = { entry ->
                    val next = if (entry is ComposerPaletteEntry.ProjectPath) {
                        insertProjectPath(composerValue.text, activeToken, entry.path)
                    } else if (entry is ComposerPaletteEntry.SlashSkill) {
                        TextFieldValue(entry.title + " " + composerValue.text.substring(activeToken.end).trimStart(' '),
                            TextRange(entry.title.length + 1))
                    } else {
                        val text = removeActiveComposerToken(composerValue.text, activeToken)
                        TextFieldValue(text, TextRange(activeToken.start.coerceAtMost(text.length)))
                    }
                    editor.edit(next)
                    onMessageChange(next.text)
                    when (entry) {
                        is ComposerPaletteEntry.Resource -> onAddAttachment(entry.input, null)
                        is ComposerPaletteEntry.Command -> onCommand(entry.command)
                        is ComposerPaletteEntry.ProjectPath, is ComposerPaletteEntry.SlashSkill -> Unit
                    }
                },
            )
            Spacer(Modifier.height(6.dp))
        }
        if (isShellMode) {
            ShellModeBanner(
                target = requireNotNull(shellTarget),
                blockReason = shellBlockReason,
                exitEnabled = !isSending,
                onExit = ::exitShellMode,
            )
            Spacer(Modifier.height(6.dp))
        }
        if (attachments.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                attachments.forEach { attachment ->
                    DraftAttachmentChip(
                        attachment = attachment,
                        imageLoader = imageLoader,
                        onPreviewImage = onPreviewImage,
                        onRemove = { onRemoveAttachment(attachment.id) },
                        modifier = Modifier.padding(end = 8.dp),
                        removeEnabled = !isSending,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        if (!isShellMode) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) { permissionControl() }
            androidx.compose.foundation.layout.Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                com.tapmyagent.android.ui.components.DraftTools(draftKey, project, editor,
                    !isSending && !isAddingImage, onMessageChange, if (limitedRuntime) null else ::attachImage)
            }
        }
        val compactEndExtra = (if (isAddingImage) 28.dp else 0.dp) +
            (if (isRunning && hasInput) 40.dp else 0.dp) +
            (if (onQueue != null && isRunning && hasInput && !isShellMode) 40.dp else 0.dp)
        MessageComposer(
            value = composerValue,
            onValueChange = {
                editor.edit(it)
                if (it.text != message) onMessageChange(it.text)
            },
            placeholder = if (isShellMode) "输入要在服务端执行的命令" else placeholder,
            enabled = !isSending,
            compactEndExtra = compactEndExtra,
            leadingContent = {
                if (isShellMode) {
                    Icon(
                        Icons.Rounded.Terminal,
                        contentDescription = "Shell 模式",
                        tint = MaterialTheme.statusColors.warning,
                    )
                } else {
                    ComposerAddMenu(
                        capabilities = capabilities,
                        limitedRuntime = limitedRuntime,
                        expanded = addMenuExpanded,
                        onExpandedChange = {
                            addMenuExpanded = it
                        },
                        showQuickPhrases = showQuickPhrases,
                        onShowQuickPhrases = { showQuickPhrases = it },
                        quickPhrases = quickPhrases,
                        quickPhraseSendEnabled = sendEnabled && !isSending,
                        enabled = !isSending,
                        shellEntryEnabled = !hasInput,
                        onEnterShell = shellTarget?.let {
                            { enterShellMode(composerValue.text) }
                        },
                        onPickImage = {
                            imagePicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        onAddImageAddress = { dialog = ComposerDialog.ImageAddress },
                        onManageQuickPhrases = {
                            addMenuExpanded = false
                            showQuickPhraseManager = true
                        },
                        onSelectQuickPhrase = { phrase ->
                            addMenuExpanded = false
                            onSendQuickPhrase(phrase.content)
                        },
                        onInsertTrigger = { trigger ->
                            val nextValue = insertComposerTrigger(composerValue, trigger)
                            editor.edit(nextValue)
                            onMessageChange(nextValue.text)
                            focusRequester.requestFocus()
                            keyboardController?.show()
                        },
                    )
                }
            },
            expandedContent = {
                if (isShellMode) {
                    Text(
                        text = "服务端 Shell · ${requireNotNull(shellTarget).serverName}",
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    TextButton(
                        onClick = onOpenOptions,
                        enabled = !isRunning && !isSending && (!limitedRuntime || capabilities.desktopModels),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(modelLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            },
            trailingContent = {
                if (isAddingImage) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                if (isRunning && hasInput) {
                    IconButton(
                        onClick = requireNotNull(onStop),
                        enabled = !isSending,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "停止")
                    }
                }
                if (onQueue != null && isRunning && hasInput && !isShellMode) {
                    IconButton(onClick = onQueue, enabled = sendEnabled && !isSending && !isAddingImage, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = "排队到下一回合")
                    }
                }
                val stopsActiveTurn = isRunning && !hasInput
                val action = if (stopsActiveTurn) {
                    requireNotNull(onStop)
                } else {
                    onSend
                }
                MessageComposerActionButton(
                    onClick = action,
                    enabled = if (stopsActiveTurn) {
                        sendEnabled && !isSending
                    } else {
                        hasInput && sendEnabled && !isSending && !isAddingImage &&
                            (!isShellMode || shellCommand != null && shellBlockReason == null)
                    },
                    action = if (stopsActiveTurn) {
                        MessageComposerAction.STOP
                    } else if (isShellMode) {
                        MessageComposerAction.EXECUTE
                    } else {
                        MessageComposerAction.SEND
                    },
                    isLoading = isSending,
                    contentDescription = when {
                        stopsActiveTurn -> "停止"
                        isShellMode -> "执行 Shell 命令"
                        else -> "发送"
                    },
                )
            },
            shadowElevation = 1.dp,
            focusRequester = focusRequester,
        )
    }

    if (showQuickPhraseManager) {
        QuickPhraseManagerDialog(
            phrases = quickPhrases,
            onDismiss = { showQuickPhraseManager = false },
            onAdd = onAddQuickPhrase,
            onUpdate = onUpdateQuickPhrase,
            onDelete = onDeleteQuickPhrase,
            onMoveUp = onMoveQuickPhraseUp,
            onMoveDown = onMoveQuickPhraseDown,
        )
    }

    when (dialog) {
        ComposerDialog.ImageAddress -> ImageAddressDialog(
            onDismiss = { dialog = null },
            onAdd = {
                onAddAttachment(it, null)
                dialog = null
            },
        )

        null -> Unit
    }
}

@Composable
private fun ShellModeBanner(
    target: ShellCommandTarget,
    blockReason: String?,
    exitEnabled: Boolean,
    onExit: () -> Unit,
) {
    val color = if (blockReason == null) MaterialTheme.statusColors.warning else MaterialTheme.colorScheme.error
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, color.copy(alpha = 0.58f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                Icons.Rounded.Terminal,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = color,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "服务端 Shell · ${target.serverName}",
                    style = MaterialTheme.typography.labelLarge,
                    color = color,
                )
                Text(
                    target.cwd,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    blockReason ?: "命令将在服务端主机直接执行，不受线程沙箱和审批策略限制",
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                )
            }
            IconButton(
                onClick = onExit,
                enabled = exitEnabled,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "退出 Shell 模式",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

internal fun composerModelLabel(
    model: String?,
    reasoningEffort: String?,
    models: List<ModelOption>,
): String {
    val selectedModel = models.firstOrNull { it.model == model }
    return listOfNotNull(
        selectedModel?.displayName ?: model ?: "默认模型",
        reasoningEffort,
    ).joinToString(" · ")
}

@Composable
internal fun ActivePlanCard(plan: ActiveTurnPlan) {
    val currentStepNumber = activePlanStepNumber(plan.steps)
    val progressLabel = "$currentStepNumber/${plan.steps.size}"
    val summary = plan.steps.firstOrNull { it.status == PlanStepStatus.IN_PROGRESS }?.text
        ?: plan.steps.firstOrNull { it.status == PlanStepStatus.PENDING }?.text
        ?: "计划步骤已完成"
    var expanded by remember { mutableStateOf(false) }
    val expansionTarget = expanded
    val expansionPhase = rememberContentExpansionPhase(expansionTarget)
    val bodyAlpha by animateFloatAsState(
        targetValue = if (expansionPhase.bodyVisible) 1f else 0f,
        animationSpec = tween(EXPANDABLE_CONTENT_FADE_DURATION_MILLIS),
        label = "工作计划内容透明度",
    )
    val arrowRotation by animateFloatAsState(
        targetValue = if (expansionTarget) 180f else 0f,
        animationSpec = tween(EXPANDABLE_CONTENT_FADE_DURATION_MILLIS),
        label = "工作计划展开箭头",
    )

    Surface(
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.animateContentSize(
                animationSpec = tween(EXPANDABLE_CONTENT_SIZE_ANIMATION_DURATION_MILLIS),
            ),
        ) {
            Row(
                modifier = Modifier
                    .then(if (expansionPhase.bodyIncluded) Modifier.fillMaxWidth() else Modifier)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .semantics {
                        stateDescription = if (expansionTarget) "已展开" else "已收起"
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = 24.dp)
                        .clearAndSetSemantics {
                            contentDescription = "第 $currentStepNumber 步，共 ${plan.steps.size} 步"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Crossfade(
                        targetState = progressLabel,
                        animationSpec = tween(PLAN_STEP_PROGRESS_FADE_DURATION_MILLIS),
                        label = "工作计划步骤进度",
                    ) { visibleProgress ->
                        Text(
                            text = visibleProgress,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = summary,
                    modifier = Modifier.widthIn(max = 400.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).rotate(arrowRotation),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expansionPhase.bodyIncluded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                        .graphicsLayer { alpha = bodyAlpha },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    plan.explanation?.takeIf(String::isNotBlank)?.let { explanation ->
                        Text(
                            text = explanation,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    plan.steps.forEach { step ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                        ) {
                            val (icon, description) = when (step.status) {
                                PlanStepStatus.COMPLETED -> Icons.Rounded.Check to "已完成"
                                PlanStepStatus.IN_PROGRESS -> Icons.Rounded.HourglassTop to "进行中"
                                PlanStepStatus.PENDING -> Icons.Rounded.RadioButtonUnchecked to "待处理"
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = description,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = step.text,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun activePlanStepNumber(steps: List<TurnPlanStep>): Int {
    require(steps.isNotEmpty())
    val currentStepIndex = steps.indexOfFirst { it.status == PlanStepStatus.IN_PROGRESS }
        .takeIf { it >= 0 }
        ?: steps.indexOfFirst { it.status == PlanStepStatus.PENDING }.takeIf { it >= 0 }
        ?: steps.lastIndex
    return currentStepIndex + 1
}

@Composable
private fun ComposerAddMenu(
    capabilities: EngineCapabilities,
    limitedRuntime: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    showQuickPhrases: Boolean,
    onShowQuickPhrases: (Boolean) -> Unit,
    quickPhrases: List<QuickPhrase>,
    quickPhraseSendEnabled: Boolean,
    enabled: Boolean,
    shellEntryEnabled: Boolean,
    onEnterShell: (() -> Unit)?,
    onPickImage: () -> Unit,
    onAddImageAddress: () -> Unit,
    onManageQuickPhrases: () -> Unit,
    onSelectQuickPhrase: (QuickPhrase) -> Unit,
    onInsertTrigger: (Char) -> Unit,
) {
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { nextExpanded ->
            if (nextExpanded) onShowQuickPhrases(false)
            onExpandedChange(nextExpanded)
        },
    ) {
        val addButtonColors = IconButtonDefaults.iconButtonColors()
        Icon(
            imageVector = Icons.Rounded.Add,
            contentDescription = "更多输入方式",
            modifier = Modifier
                .size(48.dp)
                .menuAnchor(
                    type = ExposedDropdownMenuAnchorType.SecondaryEditable,
                    enabled = enabled,
                )
                .padding(12.dp),
            tint = if (enabled) addButtonColors.contentColor else addButtonColors.disabledContentColor,
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            modifier = Modifier.widthIn(min = 280.dp, max = 400.dp),
            matchAnchorWidth = false,
        ) {
            if (showQuickPhrases) {
                QuickPhraseMenuContent(
                    phrases = quickPhrases,
                    selectionEnabled = quickPhraseSendEnabled,
                    onBack = { onShowQuickPhrases(false) },
                    onManage = onManageQuickPhrases,
                    onSelect = onSelectQuickPhrase,
                )
            } else {
                DropdownMenuItem(
                    text = { Text("快捷短语") },
                    leadingIcon = { Icon(Icons.Rounded.Description, contentDescription = null) },
                    onClick = { onShowQuickPhrases(true) },
                )
                if (capabilities.pathSuggestions) DropdownMenuItem(
                    text = { Text("项目路径") }, onClick = { onExpandedChange(false); onInsertTrigger('@') },
                )
                if (capabilities.slashSkills) DropdownMenuItem(
                    text = { Text("技能与工作流") }, onClick = { onExpandedChange(false); onInsertTrigger('/') },
                )
                if (!limitedRuntime) HorizontalDivider()
                if (!limitedRuntime) DropdownMenuItem(
                    text = { Text("设备图片") },
                    leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                    onClick = {
                        onExpandedChange(false)
                        onPickImage()
                    },
                )
                if (!limitedRuntime) {
                    DropdownMenuItem(
                        text = { Text("图片地址") },
                        leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null) },
                        onClick = {
                            onExpandedChange(false)
                            onAddImageAddress()
                        },
                    )
                    HorizontalDivider()
                    if (capabilities.skills) DropdownMenuItem(
                        text = { Text("Skill") },
                        leadingIcon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null) },
                        onClick = {
                            onExpandedChange(false)
                            onInsertTrigger('$')
                        },
                    )
                    if (capabilities.mentions) DropdownMenuItem(
                        text = { Text(if (capabilities.files) "项目文件与引用" else "应用与插件") },
                        leadingIcon = { Icon(Icons.Rounded.Apps, contentDescription = null) },
                        onClick = {
                            onExpandedChange(false)
                            onInsertTrigger('@')
                        },
                    )
                }
                if (onEnterShell != null) {
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text("服务端 Shell")
                                Text(
                                    if (shellEntryEnabled) {
                                        "在当前服务器直接执行命令"
                                    } else {
                                        "请先清空输入与附件"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        },
                        leadingIcon = { Icon(Icons.Rounded.Terminal, contentDescription = null) },
                        enabled = shellEntryEnabled,
                        onClick = {
                            onExpandedChange(false)
                            onEnterShell()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageAddressDialog(
    onDismiss: () -> Unit,
    onAdd: (UserInputPart) -> Unit,
) {
    var kind by rememberSaveable { mutableStateOf(ManualAttachment.IMAGE_URL) }
    var value by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加图片地址") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OptionChipRow(
                    values = ManualAttachment.entries,
                    selected = kind,
                    label = { if (it == ManualAttachment.IMAGE_URL) "图片 URL" else "服务端图片" },
                    onSelect = { kind = it },
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(
                            if (kind == ManualAttachment.IMAGE_URL) "URL 或 data URL" else "服务端绝对路径",
                        )
                    },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onAdd(
                        if (kind == ManualAttachment.IMAGE_URL) UserInputPart.Image(value.trim())
                        else UserInputPart.LocalImage(value.trim()),
                    )
                },
                enabled = value.isNotBlank(),
            ) {
                Text("添加")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private enum class ComposerDialog {
    ImageAddress,
}

private enum class ManualAttachment {
    IMAGE_URL,
    LOCAL_IMAGE,
}
