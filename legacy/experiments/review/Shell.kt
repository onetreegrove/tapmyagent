package com.hebo.codex.ui.screens.chat
internal fun isShellCommandInput(message: String): Boolean = message.startsWith('!')

internal fun shellCommandFromInput(message: String): String? = message
    .takeIf(::isShellCommandInput)
    ?.drop(1)
    ?.trim()
    ?.takeIf(String::isNotEmpty)

internal fun shellModeEntryBlockReason(message: String, attachmentCount: Int): String? = when {
    message.isNotBlank() -> "Shell 模式只能从空输入开始"
    attachmentCount > 0 -> "进入 Shell 模式前请先移除附件"
    else -> null
}

internal fun messageAfterExitingShellMode(message: String): String {
    require(isShellCommandInput(message)) { "当前输入不是 Shell 模式" }
    return message.drop(1)
}

internal fun shellCommandBlockReason(
    message: String,
    attachmentCount: Int,
    isRunning: Boolean,
): String? {
    if (!isShellCommandInput(message)) return null
    return when {
        isRunning -> "当前任务结束后才能执行 Shell 命令"
        attachmentCount > 0 -> "Shell 命令不能包含附件"
        else -> null
    }
}
