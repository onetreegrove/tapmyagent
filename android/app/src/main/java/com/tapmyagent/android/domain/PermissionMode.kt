package com.tapmyagent.android.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class PermissionMode(
    val label: String,
    val description: String,
    val sandbox: SandboxMode?,
    val policy: ApprovalPolicy?,
    val reviewer: ApprovalReviewer?,
) {
    INHERIT("跟随会话", "不覆盖服务端已有权限，也不会撤销已生效的授权。", null, null, null),
    READ_ONLY("只读", "可查看文件，禁止写入和提权。", SandboxMode.READ_ONLY, ApprovalPolicy.NEVER, ApprovalReviewer.USER),
    MANUAL("手动审批", "项目内可读写，额外权限由你决定。", SandboxMode.WORKSPACE_WRITE, ApprovalPolicy.ON_REQUEST, ApprovalReviewer.USER),
    AUTO("自动审批", "自动审查器评估额外权限，可以批准或拒绝。", SandboxMode.WORKSPACE_WRITE, ApprovalPolicy.ON_REQUEST, ApprovalReviewer.AUTO_REVIEW),
    PROJECT("项目内免审批", "在项目沙箱内执行，超出权限的操作会被拒绝。", SandboxMode.WORKSPACE_WRITE, ApprovalPolicy.NEVER, ApprovalReviewer.USER),
    FULL("完全放行", "关闭沙箱和审批，可访问主机账户有权访问的文件和网络。", SandboxMode.DANGER_FULL_ACCESS, ApprovalPolicy.NEVER, ApprovalReviewer.USER),
}

data class PermissionPreferences(
    val remembered: PermissionMode = PermissionMode.INHERIT,
    val newTasks: PermissionMode = PermissionMode.INHERIT,
)

data class PermissionSelection(val mode: PermissionMode, val rememberThread: Boolean, val changeDefault: Boolean) {
    fun applyTo(previous: PermissionPreferences) = PermissionPreferences(
        remembered = if (rememberThread) mode else PermissionMode.INHERIT,
        newTasks = if (changeDefault) mode else previous.newTasks,
    )
}

private val permissionKeys = setOf("sandbox_mode", "sandbox_workspace_write", "approval_policy", "approvals_reviewer")

private fun ThreadOptions.permissionConfig(): JsonObject? = configJson?.takeIf { it.isNotBlank() }?.let { raw ->
    runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()?.takeIf { config ->
        config.keys.any { it in permissionKeys }
    }
}

fun ThreadOptions.withMode(mode: PermissionMode): ThreadOptions {
    val config = permissionConfig()
    return copy(
        approvalPolicy = mode.policy, approvalsReviewer = mode.reviewer, sandboxMode = mode.sandbox,
        configJson = if (config == null) configJson else JsonObject(config - permissionKeys).toString(),
    )
}

fun TurnOptions.withMode(mode: PermissionMode) = copy(
    approvalPolicy = mode.policy, approvalsReviewer = mode.reviewer, sandboxMode = mode.sandbox,
    sandboxNetworkAccess = false, sandboxWritableRoots = emptyList(),
    sandboxExcludeTmpdirEnvVar = false, sandboxExcludeSlashTmp = false,
)

data class PermissionLabel(val text: String, val danger: Boolean = false, val mode: PermissionMode? = null)

private fun labelFor(
    sandbox: SandboxMode?, policy: ApprovalPolicy?, reviewer: ApprovalReviewer?,
    custom: Boolean = false,
): PermissionLabel {
    val match = PermissionMode.entries.firstOrNull {
        it.sandbox == sandbox && it.policy == policy && (it.reviewer == reviewer || policy == ApprovalPolicy.NEVER)
    }?.takeUnless { custom }
    val danger = sandbox == SandboxMode.DANGER_FULL_ACCESS
    val label = match?.label ?: if (danger) "不受限制" else "自定义"
    return PermissionLabel(label, danger, match)
}

fun ThreadOptions.permissionLabel(): PermissionLabel {
    val config = permissionConfig()
    val rawSandbox = (config?.get("sandbox_mode") as? JsonPrimitive)?.content
    val effective = if (rawSandbox == SandboxMode.DANGER_FULL_ACCESS.wireValue) SandboxMode.DANGER_FULL_ACCESS else sandboxMode
    val result = labelFor(effective, approvalPolicy, approvalsReviewer, custom = config != null)
    return if (result.mode == PermissionMode.INHERIT) result.copy(text = "服务器默认") else result
}

fun TurnOptions.permissionLabel() = labelFor(
    sandboxMode, approvalPolicy, approvalsReviewer,
    sandboxNetworkAccess || sandboxWritableRoots.isNotEmpty() || sandboxExcludeTmpdirEnvVar || sandboxExcludeSlashTmp,
)

fun ConversationState.permissionLabel(): PermissionLabel {
    if (lockedSnapshotAt != null) return PermissionLabel("只读历史")
    val raw = sandbox ?: return PermissionLabel("权限未知")
    val config = if (raw.startsWith("{")) runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() else null
    val type = (config?.get("type") as? JsonPrimitive)?.content ?: raw
    val mode = when (type) {
        "readOnly", "read-only" -> SandboxMode.READ_ONLY
        "workspaceWrite", "workspace-write" -> SandboxMode.WORKSPACE_WRITE
        "dangerFullAccess", "danger-full-access" -> SandboxMode.DANGER_FULL_ACCESS
        else -> return PermissionLabel("自定义")
    }
    return labelFor(
        mode, ApprovalPolicy.entries.find { it.wireValue == approvalPolicy },
        ApprovalReviewer.entries.find { it.wireValue == approvalsReviewer },
        custom = mode != SandboxMode.DANGER_FULL_ACCESS &&
            (config?.get("networkAccess")?.toString() == "true" ||
                config?.get("writableRoots")?.toString()?.let { it != "[]" && it != "null" } == true),
    )
}

// turn/start overrides are sticky on the server. Steering and queueing do not carry them.
internal fun ConversationState.afterAcceptedOptions(options: TurnOptions) = copy(
    approvalPolicy = options.approvalPolicy?.wireValue ?: approvalPolicy,
    approvalsReviewer = options.approvalsReviewer?.wireValue ?: approvalsReviewer,
    sandbox = options.sandboxMode?.let {
        if (it != SandboxMode.DANGER_FULL_ACCESS && (options.sandboxNetworkAccess || options.sandboxWritableRoots.isNotEmpty()))
            "custom" else it.wireValue
    } ?: sandbox,
)
