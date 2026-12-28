package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.AppServerConnection
import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.remote.requiredArray
import com.tapmyagent.android.data.remote.requiredString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal suspend fun AppServerConnection.desktopCatalog(): DesktopCatalog {
    check(capabilities?.desktopProjects == true)
    val reply = request("project/list").jsonObject
    val threads = reply.requiredArray("threads").map { ProtocolMapper.threadSummary(it.jsonObject) }.groupBy { it.cwd }
    return DesktopCatalog(
        continuation = reply["continuation"]?.toString() == "true",
        online = reply["desktopOnline"]?.toString() == "true",
        projects = reply.requiredArray("projects").map {
            val obj = it.jsonObject
            val path = obj.requiredString("path")
            val list = threads[path].orEmpty()
            DesktopProject(path, obj.requiredString("name"),
                obj.requiredArray("folders").map { dir -> (dir as JsonPrimitive).content }, list)
        }.sortedByDescending { it.threads.firstOrNull()?.updatedAt ?: 0L },
    )
}
