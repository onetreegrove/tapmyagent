@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.R
import com.tapmyagent.android.ui.components.PermissionApplyButton
import com.tapmyagent.android.domain.ApprovalPolicy
import com.tapmyagent.android.domain.ApprovalReviewer
import com.tapmyagent.android.domain.ModelOption
import com.tapmyagent.android.domain.Personality
import com.tapmyagent.android.domain.ReasoningSummary
import com.tapmyagent.android.domain.ReviewDelivery
import com.tapmyagent.android.domain.ReviewTarget
import com.tapmyagent.android.domain.SandboxMode
import com.tapmyagent.android.domain.ThreadGoal
import com.tapmyagent.android.domain.ThreadGoalStatus
import com.tapmyagent.android.domain.TokenUsage
import com.tapmyagent.android.domain.TurnOptions
import com.tapmyagent.android.ui.displayDescriptionRes
import com.tapmyagent.android.ui.displayLabelRes
import com.tapmyagent.android.ui.formatCompactCount
import com.tapmyagent.android.ui.formatPercent
import com.tapmyagent.android.ui.components.AnchoredDetailsPopup
import com.tapmyagent.android.ui.components.ExpandableErrorDetails
import com.tapmyagent.android.ui.components.OptionChipRow
import com.tapmyagent.android.ui.components.SettingDescription
import com.tapmyagent.android.ui.components.RemainingLinearProgressIndicator

private val ConversationStatisticsPopupWidth = 300.dp

@Composable
internal fun TurnOptionsSheet(
    value: TurnOptions,
    currentDanger: Boolean,
    modelListState: ModelListState,
    onDismiss: () -> Unit,
    onRetryModels: () -> Unit,
    onSave: (TurnOptions) -> Unit,
) {
    var options by remember(value) { mutableStateOf(value) }
    var writableRoots by remember(value) { mutableStateOf(value.sandboxWritableRoots.joinToString("\n")) }
    var showAdvanced by rememberSaveable(value) { mutableStateOf(false) }
    val models = (modelListState as? ModelListState.Ready)?.models.orEmpty()
    val selectableModels = models.filterNot(ModelOption::hidden)
    val model = selectableModels.firstOrNull { it.model == options.model }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("下一轮设置", style = MaterialTheme.typography.titleLarge)
            Text(
                "新回合发送时应用。服务端可能沿用审批和沙箱权限，追加指令不会变更当前权限。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("模型", style = MaterialTheme.typography.labelLarge)
            when (modelListState) {
                ModelListState.Idle,
                ModelListState.Loading,
                -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("正在加载模型", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                is ModelListState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ExpandableErrorDetails(modelListState.error)
                    TextButton(onClick = onRetryModels) { Text("重试") }
                }

                is ModelListState.Ready -> if (selectableModels.isEmpty()) {
                    Text("当前服务端没有可选模型", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    OptionChipRow(
                        values = listOf<ModelOption?>(null) + selectableModels,
                        selected = model,
                        label = { it?.displayName ?: "会话默认" },
                        onSelect = { selected ->
                            options = options.copy(
                                model = selected?.model,
                                serviceTier = selected?.defaultServiceTier,
                                reasoningEffort = selected?.defaultReasoningEffort,
                            )
                        },
                    )
                }
            }
            model?.reasoningEfforts?.takeIf(List<*>::isNotEmpty)?.let { efforts ->
                Text("推理强度", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = listOf<String?>(null) + efforts.map { it.value },
                    selected = options.reasoningEffort,
                    label = { effort -> effort ?: "默认" },
                    onSelect = { options = options.copy(reasoningEffort = it) },
                )
            }
            Text("审批者", style = MaterialTheme.typography.labelLarge)
            OptionChipRow(
                values = listOf<ApprovalReviewer?>(null) + ApprovalReviewer.entries,
                selected = options.approvalsReviewer,
                label = { it?.let { value -> stringResource(value.displayLabelRes) }
                    ?: stringResource(R.string.common_default) },
                onSelect = { options = options.copy(approvalsReviewer = it) },
            )
            options.approvalsReviewer?.let { SettingDescription(stringResource(it.displayDescriptionRes)) }
            Text("审批策略", style = MaterialTheme.typography.labelLarge)
            OptionChipRow(
                values = listOf<ApprovalPolicy?>(null) + ApprovalPolicy.entries,
                selected = options.approvalPolicy,
                label = { it?.let { value -> stringResource(value.displayLabelRes) }
                    ?: stringResource(R.string.common_default) },
                onSelect = { options = options.copy(approvalPolicy = it) },
            )
            options.approvalPolicy?.let { SettingDescription(stringResource(it.displayDescriptionRes)) }
            Text("沙箱", style = MaterialTheme.typography.labelLarge)
            OptionChipRow(
                values = listOf<SandboxMode?>(null) + SandboxMode.entries,
                selected = options.sandboxMode,
                label = { it?.let { value -> stringResource(value.displayLabelRes) }
                    ?: stringResource(R.string.common_default) },
                onSelect = { options = options.copy(sandboxMode = it) },
            )
            options.sandboxMode?.let {
                SettingDescription(
                    stringResource(it.displayDescriptionRes),
                    critical = it == SandboxMode.DANGER_FULL_ACCESS,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 2.dp))
            TextButton(onClick = { showAdvanced = !showAdvanced }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showAdvanced) "收起高级设置" else "展开高级设置")
            }
            if (showAdvanced) {
                OutlinedTextField(
                    value = options.cwd.orEmpty(),
                    onValueChange = { options = options.copy(cwd = it.ifBlank { null }) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("工作目录覆盖，可留空") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = options.model.orEmpty(),
                    onValueChange = { options = options.copy(model = it.ifBlank { null }) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("模型 ID，可留空") },
                    singleLine = true,
                )
                model?.serviceTiers?.takeIf(List<*>::isNotEmpty)?.let { tiers ->
                    Text("服务层级", style = MaterialTheme.typography.labelLarge)
                    OptionChipRow(
                        values = listOf<String?>(null) + tiers.map { it.value },
                        selected = options.serviceTier,
                        label = { tier -> tiers.firstOrNull { it.value == tier }?.label ?: "默认" },
                        onSelect = { options = options.copy(serviceTier = it) },
                    )
                }
                OutlinedTextField(
                    value = options.serviceTier.orEmpty(),
                    onValueChange = { options = options.copy(serviceTier = it.ifBlank { null }) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("服务层级，可留空") },
                    singleLine = true,
                )
                Text("推理摘要", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = listOf<ReasoningSummary?>(null) + ReasoningSummary.entries,
                    selected = options.reasoningSummary,
                    label = { it?.let { value -> stringResource(value.displayLabelRes) }
                        ?: stringResource(R.string.common_default) },
                    onSelect = { options = options.copy(reasoningSummary = it) },
                )
                if (model == null || model.supportsPersonality) {
                    Text("人格", style = MaterialTheme.typography.labelLarge)
                    OptionChipRow(
                        values = listOf<Personality?>(null) + Personality.entries,
                        selected = options.personality,
                        label = { it?.let { value -> stringResource(value.displayLabelRes) }
                            ?: stringResource(R.string.common_default) },
                        onSelect = { options = options.copy(personality = it) },
                    )
                }
                if (options.sandboxMode == SandboxMode.READ_ONLY || options.sandboxMode == SandboxMode.WORKSPACE_WRITE) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("允许网络访问", modifier = Modifier.weight(1f))
                        Switch(
                            checked = options.sandboxNetworkAccess,
                            onCheckedChange = { options = options.copy(sandboxNetworkAccess = it) },
                        )
                    }
                }
                if (options.sandboxMode == SandboxMode.WORKSPACE_WRITE) {
                    OutlinedTextField(
                        value = writableRoots,
                        onValueChange = { writableRoots = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("额外可写绝对路径，每行一个") },
                        minLines = 2,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("排除 TMPDIR", modifier = Modifier.weight(1f))
                        Switch(
                            checked = options.sandboxExcludeTmpdirEnvVar,
                            onCheckedChange = { options = options.copy(sandboxExcludeTmpdirEnvVar = it) },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("排除 /tmp", modifier = Modifier.weight(1f))
                        Switch(
                            checked = options.sandboxExcludeSlashTmp,
                            onCheckedChange = { options = options.copy(sandboxExcludeSlashTmp = it) },
                        )
                    }
                }
                OutlinedTextField(
                    value = options.outputSchema.orEmpty(),
                    onValueChange = { options = options.copy(outputSchema = it.ifBlank { null }) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("结构化输出 JSON Schema，可留空") },
                    minLines = 3,
                )
            }
            PermissionApplyButton(
                text = "应用设置",
                dangerous = options.sandboxMode == SandboxMode.DANGER_FULL_ACCESS ||
                    (options.sandboxMode == null && currentDanger && options.approvalPolicy == ApprovalPolicy.NEVER),
            ) {
                onSave(
                    options.copy(
                        sandboxWritableRoots = writableRoots.lineSequence()
                            .map(String::trim)
                            .filter(String::isNotEmpty)
                            .toList(),
                    ),
                )
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
internal fun RenameConversationDialog(
    title: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var name by rememberSaveable(title) { mutableStateOf(title) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名会话") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("会话名称") },
                singleLine = true,
            )
        },
        confirmButton = {
            Button(
                onClick = { onRename(name.trim()) },
                enabled = name.isNotBlank() && name.trim() != title,
            ) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ForkConversationSheet(
    turns: List<ForkTurn>,
    isRunning: Boolean,
    forkRequest: ForkRequest?,
    onDismiss: () -> Unit,
    onFork: (String?) -> Unit,
) {
    val canForkLatest = !isRunning
    var lastTurnId by rememberSaveable(turns, canForkLatest) {
        mutableStateOf(if (canForkLatest) null else turns.lastOrNull()?.turnId)
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("分叉会话", style = MaterialTheme.typography.titleLarge)
            Text(
                "选择新会话包含的最后一个回合",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (canForkLatest) {
                ForkSelectionCard(
                    title = "从最新状态继续",
                    supportingText = "包含当前会话的全部已完成回合",
                    selected = lastTurnId == null,
                    onClick = { lastTurnId = null },
                )
            } else {
                Text(
                    "当前回合正在执行，仅可选择已完成回合",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (turns.isNotEmpty()) {
                Text("选择历史回合", style = MaterialTheme.typography.titleSmall)
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(turns.asReversed(), key = ForkTurn::turnId) { turn ->
                    ForkSelectionCard(
                        title = turn.title,
                        supportingText = if (turn.attachmentCount > 0) {
                            "${turn.attachmentCount} 个附件"
                        } else {
                            "已完成的历史回合"
                        },
                        selected = lastTurnId == turn.turnId,
                        onClick = { lastTurnId = turn.turnId },
                    )
                }
            }
            Button(
                onClick = { onFork(lastTurnId) },
                enabled = forkRequest == null && (lastTurnId != null || canForkLatest),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("创建并打开")
            }
            TextButton(
                onClick = onDismiss,
                enabled = forkRequest == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("取消")
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ForkSelectionCard(
    title: String,
    supportingText: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = BorderStroke(
            if (selected) 2.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            RadioButton(selected = selected, onClick = null)
        }
    }
}

@Composable
internal fun ConversationStatisticsPopup(
    usage: TokenUsage?,
    onDismiss: () -> Unit,
) {
    AnchoredDetailsPopup(
        onDismissRequest = onDismiss,
        modifier = Modifier.width(ConversationStatisticsPopupWidth),
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("对话统计", style = MaterialTheme.typography.titleMedium)
            if (usage == null) {
                Text(
                    "暂无统计数据",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                ContextUsageSection(usage)
                HorizontalDivider()
                TokenUsageComparisonChart(usage)
            }
        }
    }
}

@Composable
private fun ContextUsageSection(usage: TokenUsage) {
    val contextWindow = usage.modelContextWindow?.takeIf { it > 0 }
    val contextTokens = usage.last.totalTokens
    Text("当前上下文", style = MaterialTheme.typography.titleMedium)
    if (contextWindow == null) {
        Text(
            "已用 ${formatCompactCount(contextTokens)} Token",
            style = MaterialTheme.typography.bodyMedium,
        )
    } else {
        val remainingTokens = (contextWindow - contextTokens).coerceIn(0L, contextWindow)
        val remainingRatio = remainingTokens.toFloat() / contextWindow
        Text(
            "剩余 ${formatCompactCount(remainingTokens)} / ${formatCompactCount(contextWindow)} Token" +
                " · ${formatPercent(remainingRatio * 100.0)}",
            style = MaterialTheme.typography.bodyMedium,
        )
        RemainingLinearProgressIndicator(
            remainingRatio = remainingRatio,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun TokenUsageComparisonChart(
    usage: TokenUsage,
) {
    val rows = tokenUsageComparisonRows(usage)
    val axisMaximum = rows.maxOf(TokenUsageComparisonRow::cumulativeTokens)
    val previousColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.24f)
    val latestColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.58f)
    Text("Token 用量", style = MaterialTheme.typography.titleMedium)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TokenUsageLegend(color = previousColor, label = "此前调用")
        Spacer(Modifier.width(12.dp))
        TokenUsageLegend(color = latestColor, label = "最近一次")
    }
    rows.forEach { row ->
        Column(
            modifier = Modifier.clearAndSetSemantics {
                contentDescription = "${row.label}，会话累计 ${formatCompactCount(row.cumulativeTokens)} Token，" +
                    "最近一次 ${formatCompactCount(row.latestTokens)} Token"
            },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = if (row.isDetail) 12.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    row.label,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (row.isDetail) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                Text(
                    "累计 ${formatCompactCount(row.cumulativeTokens)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "最近 ${formatCompactCount(row.latestTokens)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                if (axisMaximum > 0L && row.cumulativeTokens > 0L) {
                    val cumulativeWidth = size.width * row.cumulativeTokens.toFloat() / axisMaximum.toFloat()
                    val previousWidth = size.width * row.previousTokens.toFloat() / axisMaximum.toFloat()
                    drawRoundRect(
                        color = previousColor,
                        size = androidx.compose.ui.geometry.Size(cumulativeWidth, size.height),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f),
                    )
                    if (row.latestTokens > 0L) {
                        clipRect(left = previousWidth, right = cumulativeWidth) {
                            drawRoundRect(
                                color = latestColor,
                                size = androidx.compose.ui.geometry.Size(cumulativeWidth, size.height),
                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TokenUsageLegend(color: androidx.compose.ui.graphics.Color, label: String) {
    Box(Modifier.size(8.dp).background(color, CircleShape))
    Spacer(Modifier.width(5.dp))
    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal data class TokenUsageComparisonRow(
    val label: String,
    val cumulativeTokens: Long,
    val latestTokens: Long,
    val isDetail: Boolean = false,
) {
    val previousTokens: Long = cumulativeTokens - latestTokens

    init {
        require(latestTokens >= 0L) { "$label 的最近一次 Token 不能为负数" }
        require(previousTokens >= 0L) { "$label 的最近一次 Token 不能超过会话累计 Token" }
    }
}

internal fun tokenUsageComparisonRows(usage: TokenUsage): List<TokenUsageComparisonRow> = listOf(
    TokenUsageComparisonRow("总计", usage.total.totalTokens, usage.last.totalTokens),
    TokenUsageComparisonRow("输入", usage.total.inputTokens, usage.last.inputTokens),
    TokenUsageComparisonRow("其中缓存", usage.total.cachedInputTokens, usage.last.cachedInputTokens, isDetail = true),
    TokenUsageComparisonRow("输出", usage.total.outputTokens, usage.last.outputTokens),
    TokenUsageComparisonRow(
        "其中推理",
        usage.total.reasoningOutputTokens,
        usage.last.reasoningOutputTokens,
        isDetail = true,
    ),
)

@Composable
internal fun ReviewDialog(
    onDismiss: () -> Unit,
    onSubmit: (ReviewTarget, ReviewDelivery) -> Unit,
) {
    var type by rememberSaveable { mutableStateOf(ReviewType.UNCOMMITTED) }
    var value by rememberSaveable { mutableStateOf("") }
    var detached by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("代码审查") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OptionChipRow(
                    values = ReviewType.entries,
                    selected = type,
                    label = { it.label },
                    onSelect = { type = it },
                )
                if (type != ReviewType.UNCOMMITTED) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(type.inputLabel) },
                        minLines = if (type == ReviewType.CUSTOM) 3 else 1,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("在独立会话中审查", modifier = Modifier.weight(1f))
                    Switch(checked = detached, onCheckedChange = { detached = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val target = when (type) {
                        ReviewType.UNCOMMITTED -> ReviewTarget.UncommittedChanges
                        ReviewType.BASE_BRANCH -> ReviewTarget.BaseBranch(value.trim())
                        ReviewType.COMMIT -> ReviewTarget.Commit(value.trim())
                        ReviewType.CUSTOM -> ReviewTarget.Custom(value.trim())
                    }
                    onSubmit(target, if (detached) ReviewDelivery.DETACHED else ReviewDelivery.INLINE)
                },
                enabled = type == ReviewType.UNCOMMITTED || value.isNotBlank(),
            ) { Text("开始") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun GoalDialog(
    goal: ThreadGoal?,
    onDismiss: () -> Unit,
    onSave: (String, ThreadGoalStatus, Long?) -> Unit,
    onClear: () -> Unit,
) {
    var objective by rememberSaveable(goal?.objective) { mutableStateOf(goal?.objective.orEmpty()) }
    var budget by rememberSaveable(goal?.tokenBudget) { mutableStateOf(goal?.tokenBudget?.toString().orEmpty()) }
    var status by rememberSaveable(goal?.status) { mutableStateOf(goal?.status ?: ThreadGoalStatus.ACTIVE) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("目标管理") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = objective,
                    onValueChange = { objective = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("目标") },
                    minLines = 3,
                )
                Text("状态", style = MaterialTheme.typography.labelLarge)
                OptionChipRow(
                    values = ThreadGoalStatus.entries,
                    selected = status,
                    label = { stringResource(it.displayLabelRes) },
                    onSelect = { status = it },
                )
                OutlinedTextField(
                    value = budget,
                    onValueChange = { budget = it.filter(Char::isDigit) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Token 预算，可留空") },
                    singleLine = true,
                )
                if (goal != null) TextButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) { Text("清除目标") }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(objective.trim(), status, budget.toLongOrNull()) }, enabled = objective.isNotBlank()) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private enum class ReviewType(val label: String, val inputLabel: String) {
    UNCOMMITTED("未提交修改", ""),
    BASE_BRANCH("相对分支", "基础分支"),
    COMMIT("提交", "提交 SHA"),
    CUSTOM("自定义", "审查说明"),
}
