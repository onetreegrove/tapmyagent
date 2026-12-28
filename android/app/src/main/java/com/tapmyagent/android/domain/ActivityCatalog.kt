package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.AppServerConnection
import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.optionalString
import com.tapmyagent.android.data.remote.requiredArray
import com.tapmyagent.android.data.remote.requiredLong
import com.tapmyagent.android.data.remote.requiredString
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

@kotlinx.serialization.Serializable
data class ActivityWindow(val zoneId: String, val dayStarts: List<Long>) {
    companion object {
        fun local(zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)) =
            ActivityWindow(zone.id, listOf(0L, 1L, 6L, 29L).map {
                today.minusDays(it).atStartOfDay(zone).toEpochSecond()
            })
    }
}

internal const val GROUP_PAGE_SIZE = 20
internal class ActivitySnapshotChanged : IllegalStateException("会话列表已更新，请重新加载")

internal suspend fun AppServerConnection.activityPage(
    cursor: String? = null,
    groupKey: String? = null,
    archived: Boolean = false,
    searchTerm: String = "",
    refresh: Boolean = false,
    focusId: String? = null,
    window: ActivityWindow = ActivityWindow.local(),
    draftIds: Set<String> = emptySet(),
    snapshotId: String? = null,
    knownSnapshot: String? = null,
): ActivityPage {
    val reply = request("activity/list", buildJsonObject {
        put("limit", if (groupKey == null) 50 else GROUP_PAGE_SIZE)
        knownSnapshot?.let { put("knownSnapshot", it) }
        snapshotId?.let { put("snapshotId", it) }
        put("zoneId", window.zoneId)
        putJsonArray("dayStarts") { window.dayStarts.forEach { add(it) } }
        if (draftIds.isNotEmpty()) putJsonArray("draftIds") { draftIds.forEach { add(it) } }
        put("archived", archived)
        put("refresh", refresh)
        put("searchTerm", searchTerm.trim())
        groupKey?.let { put("groupKey", it) }
        cursor?.let { put("cursor", it) }
        focusId?.let { put("focusId", it) }
    }, timeoutMillis = 60_000).jsonObject
    return reply.activityPage(groupKey, cursor, snapshotId)
}

internal fun JsonObject.activityPage(
    groupKey: String?, cursor: String?, expectedSnapshot: String? = null,
): ActivityPage {
    val version = requiredString("snapshotId")
    require(version.isNotBlank())
    if (this["reset"]?.jsonPrimitive?.booleanOrNull == true || (expectedSnapshot != null && expectedSnapshot != version)) {
        throw ActivitySnapshotChanged()
    }
    val keys = mutableSetOf<String>()
    val catalog = groupKey == null && cursor == null
    val projects = if (catalog) requiredArray("projects").map { item ->
        val row = item.jsonObject
        val key = row.requiredString("key")
        require(key.isNotBlank() && keys.add(key)) { "项目标识无效或重复" }
        ActivityProject(
            key, row.optionalString("projectId"), row.requiredString("name"), row.requiredString("path"),
            row.requiredArray("folders").map { it.jsonPrimitive.content },
            row.requiredLong("count").also { require(it in 0..Int.MAX_VALUE.toLong()) }.toInt(),
            row.requiredLong("lastActiveAt"),
        )
    } else emptyList()
    val times = if (catalog) requiredArray("times").map { item ->
        val row = item.jsonObject
        val key = row.requiredString("key")
        require(keys.add(key)) { "时间标识重复" }
        ActivityTime(key, row.requiredLong("count").also { require(it in 1..Int.MAX_VALUE.toLong()) }.toInt())
    } else emptyList()
    val missing = if (catalog) requiredArray("missingDraftIds").map { it.jsonPrimitive.content }.toSet() else emptySet()
    val rows = requiredArray("data").map { ProtocolMapper.threadSummary(it.jsonObject) }
    require(rows.all { it.projectKey != null && it.timeKey != null &&
        (groupKey == null || it.projectKey == groupKey || it.timeKey == groupKey) })
    if (catalog) {
        require(times.sumOf { it.count } == projects.sumOf { it.count }) { "分组会话总数不一致" }
        require(rows.all { it.projectKey in keys && it.timeKey in keys })
    }
    val next = optionalString("nextCursor")
    require(next == null || next != cursor) { "会话分页游标重复" }
    val focus = (get("focus") as? JsonObject)?.let(ProtocolMapper::threadSummary)
    return ActivityPage(rows.distinctBy(ThreadSummary::id), next, projects, times, focus, missing, version)
}
