@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.ApprovalChoice
import com.tapmyagent.android.domain.ExecPolicyAmendment
import com.tapmyagent.android.domain.NetworkPolicyAmendment
import com.tapmyagent.android.domain.ApprovalDecision
import com.tapmyagent.android.domain.ApprovalType
import com.tapmyagent.android.domain.NetworkPolicyRuleAction
import com.tapmyagent.android.domain.PendingServerRequest
import kotlinx.coroutines.delay
import kotlin.math.max

@Composable
internal fun PendingRequestBanner(
    request: PendingServerRequest,
    requestCount: Int,
    onClick: () -> Unit,
) {
    val isCritical = request is PendingServerRequest.Permissions
    val icon = when (request) {
        is PendingServerRequest.Approval -> if (request.type == ApprovalType.COMMAND_EXECUTION) {
            Icons.Rounded.Code
        } else {
            Icons.Rounded.Description
        }
        is PendingServerRequest.Questions -> Icons.AutoMirrored.Rounded.HelpOutline
        is PendingServerRequest.McpElicitation -> Icons.Rounded.Extension
        is PendingServerRequest.Permissions -> Icons.Rounded.Lock
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (isCritical) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (isCritical) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(pendingRequestTitle(request), style = MaterialTheme.typography.labelLarge)
                Text(
                    if (requestCount > 1) "还有 ${requestCount - 1} 项等待处理" else pendingRequestSummary(request),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text("查看", style = MaterialTheme.typography.labelLarge)
        }
    }
}

internal fun pendingRequestTitle(request: PendingServerRequest): String = when (request) {
    is PendingServerRequest.Approval -> if (request.type == ApprovalType.COMMAND_EXECUTION) {
        "命令等待确认"
    } else {
        "文件修改等待确认"
    }

    is PendingServerRequest.Questions -> "Codex 需要你的回答"
    is PendingServerRequest.McpElicitation -> "${request.serverName} 请求确认"
    is PendingServerRequest.Permissions -> "权限请求"
}

internal fun pendingRequestSummary(request: PendingServerRequest): String = when (request) {
    is PendingServerRequest.Approval -> request.reason ?: request.command ?: request.cwd ?: "查看详情后决定"
    is PendingServerRequest.Questions -> request.questions.firstOrNull()?.question ?: "请补充信息"
    is PendingServerRequest.McpElicitation -> request.message
    is PendingServerRequest.Permissions -> request.reason ?: request.cwd
}

@Composable
internal fun PendingRequestCard(
    request: PendingServerRequest,
    cwd: String,
    onOpenRemoteFile: (RemoteFileTarget) -> Unit,
    onLinkError: (String) -> Unit,
    onApproval: (String, ApprovalChoice) -> Unit,
    onQuestions: (String, Map<String, List<String>>) -> Unit,
    onMcp: (String, String, String?) -> Unit,
    onPermissions: (String, String, Boolean, Boolean, Boolean) -> Unit,
) {
    when (request) {
        is PendingServerRequest.Approval -> ApprovalCard(
            approval = request,
            onDecision = { decision -> onApproval(request.requestKey, decision) },
        )

        is PendingServerRequest.Questions -> QuestionsCard(
            request = request,
            cwd = cwd,
            onOpenRemoteFile = onOpenRemoteFile,
            onLinkError = onLinkError,
            onSubmit = { answers -> onQuestions(request.requestKey, answers) },
        )

        is PendingServerRequest.McpElicitation -> McpElicitationCard(request) { action, content ->
            onMcp(request.requestKey, action, content)
        }

        is PendingServerRequest.Permissions -> PermissionsCard(request) { grant, session, strictAutoReview ->
            onPermissions(
                request.requestKey,
                request.requestedPermissions.responseJson,
                grant,
                session,
                strictAutoReview,
            )
        }
    }
}

@Composable
private fun ApprovalCard(
    approval: PendingServerRequest.Approval,
    onDecision: (ApprovalChoice) -> Unit,
) {
    var rule by remember(approval) { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    rule?.let { (summary, send) ->
        AlertDialog(
            onDismissRequest = { rule = null },
            title = { Text("确认保存此规则？") },
            text = {
                Text("此规则可能影响以后的请求。请核对适用范围。\n\n$summary",
                    modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = { rule = null; send() }) { Text("确认保存") } },
            dismissButton = { TextButton(onClick = { rule = null }) { Text("返回") } },
        )
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                if (approval.type == ApprovalType.COMMAND_EXECUTION) "命令等待审批" else "文件修改等待审批",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
            )
            approval.reason?.takeIf(String::isNotBlank)?.let { Text(it) }
            approval.command?.takeIf(String::isNotBlank)?.let { ShellCommandBlock(it) }
            approval.cwd?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            approval.networkHost?.let { Text("网络主机：$it") }
            approval.grantRoot?.let { Text("授权目录：$it") }
            if (approval.commandActions.isNotEmpty()) {
                Text("这条命令将执行", style = MaterialTheme.typography.labelLarge)
                approval.commandActions.forEach { CommandActionView(it) }
            }
            if (approval.decisions.isEmpty()) Text("没有可用的审批选项，请在桌面端处理。")
            approval.decisions.forEach { choice ->
                when (choice) {
                    is ApprovalDecision -> OutlinedButton(
                        onClick = { onDecision(choice) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(when (choice) {
                            ApprovalDecision.ACCEPT -> "允许一次"
                            ApprovalDecision.ACCEPT_FOR_SESSION -> "本会话允许"
                            ApprovalDecision.DECLINE -> "拒绝"
                            ApprovalDecision.CANCEL -> "拒绝并中断"
                        })
                    }
                    is ExecPolicyAmendment -> {
                        val command = choice.command.joinToString(" ")
                        PolicyProposal("以后允许执行同类命令", command, choice.responseJson)
                        OutlinedButton(
                            onClick = { rule = ("允许同类命令 · " + choice.responseJson) to { onDecision(choice) } },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("保存命令规则并允许本次操作") }
                    }
                    is NetworkPolicyAmendment -> {
                        val action = if (choice.action == NetworkPolicyRuleAction.ALLOW) "允许访问" else "阻止访问"
                        PolicyProposal("以后$action", choice.host, choice.responseJson)
                        OutlinedButton(
                            onClick = { rule = ("$action · " + choice.host) to { onDecision(choice) } },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("保存网络规则并$action") }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuestionsCard(
    request: PendingServerRequest.Questions,
    cwd: String,
    onOpenRemoteFile: (RemoteFileTarget) -> Unit,
    onLinkError: (String) -> Unit,
    onSubmit: (Map<String, List<String>>) -> Unit,
) {
    var answers by remember(request.requestKey) { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var otherQuestions by remember(request.requestKey) {
        mutableStateOf(request.questions.filter { it.options.isEmpty() }.map { it.id }.toSet())
    }
    var remainingMillis by remember(request.requestKey) {
        mutableStateOf(
            request.autoResolutionMillis?.let {
                max(0L, it - (System.currentTimeMillis() - request.receivedAtMillis))
            },
        )
    }
    LaunchedEffect(request.requestKey, request.autoResolutionMillis) {
        if (request.autoResolutionMillis != null) {
            while ((remainingMillis ?: 0L) > 0L) {
                delay(1_000)
                remainingMillis = max(
                    0L,
                    request.autoResolutionMillis - (System.currentTimeMillis() - request.receivedAtMillis),
                )
            }
        }
    }
    val canSubmit = allQuestionsAnswered(request.questions, answers) && remainingMillis != 0L
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Codex 需要你的回答", style = MaterialTheme.typography.titleMedium)
            request.questions.forEach { question ->
                Text(question.header, style = MaterialTheme.typography.labelLarge)
                SelectionContainer {
                    ChatMarkdown(
                        content = question.question,
                        cwd = cwd,
                        onOpenRemoteFile = onOpenRemoteFile,
                        onLinkError = onLinkError,
                    )
                }
                if (question.options.isNotEmpty()) {
                    question.options.forEach { option ->
                        val selected = question.id !in otherQuestions &&
                            answers[question.id].orEmpty().singleOrNull() == option.label
                        Surface(
                            onClick = {
                                otherQuestions = otherQuestions - question.id
                                answers = answers + (question.id to listOf(option.label))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Column(Modifier.weight(1f)) {
                                    Text(option.label, style = MaterialTheme.typography.labelLarge)
                                    if (option.description.isNotBlank()) {
                                        Text(
                                            option.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (question.options.isEmpty() || question.allowsOther) {
                    val selected = question.options.isEmpty() || question.id in otherQuestions
                    if (question.options.isNotEmpty()) {
                        Surface(
                            onClick = {
                                otherQuestions = otherQuestions + question.id
                                answers = answers + (question.id to emptyList())
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Text("其他回答", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    if (selected) {
                        OutlinedTextField(
                            value = answers[question.id].orEmpty().singleOrNull().orEmpty(),
                            onValueChange = { value -> answers = answers + (question.id to listOf(value)) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(if (question.isSecret) "保密回答" else "回答") },
                            visualTransformation = if (question.isSecret) {
                                PasswordVisualTransformation()
                            } else {
                                androidx.compose.ui.text.input.VisualTransformation.None
                            },
                        )
                    }
                }
            }
            remainingMillis?.let {
                Text(
                    if (it > 0L) "将在 ${(it + 999L) / 1_000L} 秒后自动处理" else "该请求正在自动处理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = { onSubmit(answers) },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("提交回答") }
        }
    }
}

@Composable
private fun McpElicitationCard(
    request: PendingServerRequest.McpElicitation,
    onDecision: (String, String?) -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    var content by rememberSaveable(request.requestKey) { mutableStateOf("") }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("${request.serverName} 请求确认", style = MaterialTheme.typography.titleMedium)
            Text(request.message)
            request.requestedSchema?.let {
                Text("该服务需要结构化响应", style = MaterialTheme.typography.labelLarge)
                ExpandableTechnicalDetails(it)
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("响应内容（JSON 格式）") },
                    minLines = 3,
                )
            }
            request.url?.let { url ->
                OutlinedButton(onClick = { uriHandler.openUri(url) }, modifier = Modifier.fillMaxWidth()) {
                    Text("打开授权页面")
                }
            }
            Button(
                onClick = { onDecision("accept", content.ifBlank { null }) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("接受") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onDecision("decline", null) }, modifier = Modifier.weight(1f)) {
                    Text("拒绝")
                }
                TextButton(onClick = { onDecision("cancel", null) }, modifier = Modifier.weight(1f)) {
                    Text("取消")
                }
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    request: PendingServerRequest.Permissions,
    onDecision: (grant: Boolean, session: Boolean, strictAutoReview: Boolean) -> Unit,
) {
    var strictAutoReview by rememberSaveable(request.requestKey) { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("权限请求", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            request.reason?.let { Text(it) }
            Text(request.cwd, style = MaterialTheme.typography.labelSmall)
            PermissionSummary(request.requestedPermissions)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("本回合后续命令严格自动审查", modifier = Modifier.weight(1f))
                Switch(checked = strictAutoReview, onCheckedChange = { strictAutoReview = it })
            }
            Button(
                onClick = { onDecision(true, false, strictAutoReview) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("允许一次") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onDecision(true, true, false) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("本会话允许")
                }
                TextButton(onClick = { onDecision(false, false, false) }, modifier = Modifier.weight(1f)) {
                    Text("拒绝")
                }
            }
        }
    }
}
