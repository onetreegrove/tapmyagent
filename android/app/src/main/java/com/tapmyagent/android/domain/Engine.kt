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
    fun supportsInput(feature: String) = runtimeTools && feature in features
    val desktopModels get() = submit && "desktop.models" in features
    val desktopDetails get() = "desktop.inspect" in features
    val desktopControl get() = submit && "desktop.control" in features
    val desktopAutomations get() = desktopDetails && "desktop.automations" in features
    val desktopFiles get() = "desktop.files" in features
    val archives get() = runtimeTools || "thread.archives" in features
    val pathSuggestions get() = submit && "input.paths" in features
    val slashSkills get() = submit && "input.slashSkills" in features
    val shell get() = supportsInput("thread.shell")
    val files get() = supportsInput("input.files")
    val skills get() = supportsInput("input.skills")
    val apps get() = supportsInput("input.apps")
    val plugins get() = supportsInput("input.plugins")
    val mentions get() = files || apps || plugins
    val modelSelection get() = "model.select" in features
    val desktopQuota get() = "desktop.quota" in features
    val showsQuota get() = account || desktopQuota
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
        "fs/getMetadata", "fs/readFile" -> runtimeTools || desktopFiles
        "desktop/inspect" -> desktopDetails
        "desktop/control" -> desktopControl
        "desktop/quota" -> desktopQuota
        "input/paths" -> pathSuggestions
        "input/slashSkills" -> slashSkills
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
