package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.requiredArray
import com.tapmyagent.android.data.remote.requiredString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class Engine(
    val id: String,
    val name: String,
    val protocol: String,
    val status: String,
    val features: Set<String>,
) {
    val compatible get() = protocol == "agent-v1" && "thread.list" in features &&
        "activity.groups" in features && "activity.snapshots" in features
    val available get() = compatible && status in setOf("online", "history")
    val capabilities get() = EngineCapabilities(if (available) features else emptySet())
    val statusLabel get() = when {
        status == "offline" -> "离线"
        !compatible -> "协议不支持"
        status == "history" -> "可读历史"
        status == "online" -> "在线"
        else -> "不可用"
    }
}

data class EngineCapabilities(private val features: Set<String> = emptySet()) {
    val nativeProjects get() = "project.list" in features
    val runtimeTools get() = "runtime.full" in features
    val modelSelection get() = "model.select" in features
    val account get() = "account.read" in features
    val newThreads get() = "thread.create" in features
    val receipts get() = "message.receipt" in features
    val submit get() = receipts && "message.submit" in features
    val watch get() = "thread.watch" in features

    internal fun supportsRequest(method: String) = when (method) {
        "thread/list", "thread/loaded/list", "thread/resume", "thread/read",
        "thread/turns/list", "thread/items/list", "thread/unsubscribe" -> "thread.list" in features
        "thread/start" -> newThreads
        "project/list" -> nativeProjects
        "activity/search" -> "activity.search" in features
        "activity/list" -> "activity.groups" in features && "activity.snapshots" in features
        "message/submit" -> submit
        "message/receipt" -> receipts
        "model/list" -> modelSelection
        "device/pair", "engines/list" -> false
        else -> runtimeTools
    }
}

internal fun JsonObject.engineList(): List<Engine> {
    val ids = mutableSetOf<String>()
    return requiredArray("engines").map { item ->
        val obj = item.jsonObject
        val id = obj.requiredString("id")
        require(id.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")) && ids.add(id)) { "无效或重复的引擎 ID" }
        val name = obj.requiredString("name").trim()
        require(name.isNotEmpty() && name.length <= 128 && name.none { it.isISOControl() })
        Engine(id, name, obj.requiredString("protocol"), obj.requiredString("status"),
            obj.requiredArray("capabilities").map { it.jsonPrimitive.content }.toSet())
    }
}
