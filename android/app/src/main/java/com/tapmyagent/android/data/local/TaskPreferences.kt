package com.tapmyagent.android.data.local

import android.content.Context
import com.tapmyagent.android.domain.ThreadAttention

// Only identifiers, flags and decision labels are stored, never prompts, command text or credentials.
internal class TaskPreferences(context: Context) {
    private val data = context.applicationContext.getSharedPreferences("task_center", Context.MODE_PRIVATE)

    fun listPosition(server: String, projects: Boolean): Pair<Int, Int> {
        val key = "$server:list:$projects"
        return data.getInt(key, 0) to data.getInt("$key:offset", 0)
    }

    fun saveListPosition(server: String, projects: Boolean, index: Int, offset: Int) {
        val key = "$server:list:$projects"
        data.edit().putInt(key, index).putInt("$key:offset", offset).apply()
    }

    fun lastThread(server: String) = data.getString("$server:last", null)
    fun rememberThread(server: String, id: String?) = data.edit().putString("$server:last", id).apply()
    fun lastProject(server: String) = data.getString("$server:project", null)
    fun rememberProject(server: String, id: String) = data.edit().putString("$server:project", id).apply()
    fun favorites(server: String) = data.getStringSet("$server:favorites", null).orEmpty().toSet()
    fun favorites(server: String, ids: Set<String>) = data.edit().putStringSet("$server:favorites", ids).apply()
    fun cursor(server: String, key: String, fallback: Int) = data.getInt("$server:cursor:" + opaque(key), fallback)
    fun saveCursor(server: String, key: String, pos: Int) = data.edit().putInt("$server:cursor:" + opaque(key), pos).apply()
    fun anchor(server: String, thread: String) = data.getString("$server:anchor:$thread", null)
    fun anchor(server: String, thread: String, key: String?) = data.edit().putString("$server:anchor:$thread", key).apply()
    fun lastRead(server: String, thread: String) = data.getString("$server:read:$thread", null)
    fun lastRead(server: String, thread: String, turn: String) = data.edit().putString("$server:read:$thread", turn).apply()

    fun activityByProject(server: String) = data.getBoolean("$server:activity-projects", false)

    fun setActivityByProject(server: String, enabled: Boolean) {
        data.edit().putBoolean("$server:activity-projects", enabled).apply()
    }

    private fun activityKey(server: String, byProject: Boolean) =
        "$server:activity:" + if (byProject) "projects" else "time"

    fun activityOverrides(server: String, byProject: Boolean): Map<String, Boolean> =
        data.getStringSet(activityKey(server, byProject), null).orEmpty()
            .associate { it.drop(1) to it.startsWith("+") }

    fun setActivityOverrides(server: String, byProject: Boolean, overrides: Map<String, Boolean>) {
        val entries = overrides.mapTo(mutableSetOf()) { (id, open) -> (if (open) "+" else "-") + id }
        data.edit().putStringSet(activityKey(server, byProject), entries).apply()
    }

    fun unread(server: String): Map<String, ThreadAttention> {
        val prefix = "$server:result:"
        return data.all.mapNotNull { (key, value) ->
            if (!key.startsWith(prefix)) return@mapNotNull null
            val result = when (value) {
                ThreadAttention.READY.name -> ThreadAttention.READY
                ThreadAttention.FAILED.name -> ThreadAttention.FAILED
                else -> return@mapNotNull null
            }
            key.removePrefix(prefix) to result
        }.toMap()
    }

    fun record(server: String, thread: String, status: ThreadAttention?) {
        val key = "$server:result:$thread"
        val value = status?.takeIf { it == ThreadAttention.READY || it == ThreadAttention.FAILED }?.name
        if (data.getString(key, null) != value) data.edit().putString(key, value).apply()
    }

    fun watch(server: String, thread: String, turn: String?) {
        val key = "$server:watch:$thread"
        if (data.getString(key, null) != turn) data.edit().putString(key, turn).apply()
    }

    fun watching(server: String): Map<String, String> {
        val prefix = "$server:watch:"
        return data.all.mapNotNull { (key, value) ->
            if (!key.startsWith(prefix) || value !is String) null else key.removePrefix(prefix) to value
        }.toMap()
    }

    fun currentTurn(server: String, thread: String) = data.getString("$server:watch:$thread", null)

    fun pinned(server: String) = data.getStringSet("$server:pins", null).orEmpty().toSet()
    fun pin(server: String, ids: Set<String>) = data.edit().putStringSet("$server:pins", ids).apply()
    fun silenced(server: String): Set<String> {
        val prefix = "$server:mute:"
        return data.all.keys.filter { it.startsWith(prefix) && it != prefix }.map { it.removePrefix(prefix) }.toSet()
    }

    fun muted(server: String, thread: String? = null) =
        data.getBoolean("$server:mute:" + thread.orEmpty(), false)
    fun mute(server: String, thread: String?, value: Boolean) {
        val key = "$server:mute:" + thread.orEmpty()
        if (value) data.edit().putBoolean(key, true).apply() else data.edit().remove(key).apply()
    }

    fun history(server: String, thread: String) =
        data.getString("$server:approvals:$thread", null).orEmpty().lines().filter { it.isNotBlank() }

    fun logApproval(server: String, thread: String, label: String) {
        val time = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date())
        val entries = listOf("$time  $label") + history(server, thread)
        data.edit().putString("$server:approvals:$thread", entries.take(20).joinToString("\n")).apply()
    }

    fun forget(server: String, thread: String) {
        data.edit().remove("$server:approvals:$thread").apply()
        if (lastThread(server) == thread) rememberThread(server, null)
        anchor(server, thread, null)
        data.edit().remove("$server:read:$thread").apply()
        watch(server, thread, null)
        record(server, thread, null)
        mute(server, thread, false)
        pin(server, pinned(server) - thread)
    }

    fun clear(server: String) {
        val edit = data.edit()
        data.all.keys.filter { it.startsWith("$server:") }.forEach { edit.remove(it) }
        edit.apply()
    }
}
