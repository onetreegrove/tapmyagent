package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.optionalString
import java.net.URI
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Ephemeral, only issued by a live desktop subscription. Never cache this key in a draft.
data class DesktopLive(
    val label: String,
    val key: String?,
    val waiting: Boolean,
    val failed: Boolean,
    val turnEnded: Boolean,
)

// A Stop hook can precede the idle snapshot. Only the snapshot can release the outbox.
internal val ConversationState.desktopTaskRunning: Boolean
    get() = isRunning && desktopLive?.turnEnded != true

internal fun JsonObject.desktopLive(): DesktopLive? {
    val live = this["desktopLive"] as? JsonObject ?: return null
    val reason = live.optionalString("reason")
    val tool = live.optionalString("tool")?.take(48)?.let { " · $it" }.orEmpty()
    val phase = live.optionalString("phase")
    val stopped = reason == "USER_CANCELED" || reason == "TERMINAL_CUSTOM_HOOK"
    val failed = reason == "ERROR"
    val fullyIdle = live["fullyIdle"] == JsonPrimitive(true)
    val label = when (phase) {
        "SessionStart" -> "会话启动"
        "PreInvocation" -> "模型处理中"
        "PostInvocation" -> "模型调用结束"
        "PreToolUse" -> "执行工具$tool"
        "PostToolUse" -> "工具返回$tool"
        "Stop" -> when {
            failed -> "执行出错"
            stopped -> "本轮已停止"
            !fullyIdle -> "后台任务仍在运行"
            else -> "本轮已结束"
        }
        else -> return null
    }
    return DesktopLive(label, live.optionalString("key"), live["waiting"] == JsonPrimitive(true), failed,
        turnEnded = phase == "Stop" && (stopped || failed || fullyIdle))
}

// Accept links issued by Antigravity only. Never manufacture a conversation URL.
internal fun officialRemoteUrl(input: String): String? {
    val link = input.trim()
    if (link.isEmpty()) return "https://antigravity.google.com/"
    if (link.length > 4096) return null
    val uri = runCatching { URI(link) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.rawAuthority !in setOf("antigravity.google.com", "antigravity.google")) return null
    val path = uri.rawPath ?: return null
    if (!Regex("/(r|remote)/[^/].*").matches(path) || uri.normalize() != uri ||
        uri.path.split('/').any { it == "." || it == ".." }) return null
    return link
}

internal fun JsonObject.historyWarning(): UserFacingError? =
    if (this["historyPartial"] == kotlinx.serialization.json.JsonPrimitive(true))
        UserFacingError("实时步骤暂时无法读取，当前仅显示已同步的历史。请稍后刷新。")
    else null
