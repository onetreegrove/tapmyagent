package com.tapmyagent.android.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.tapmyagent.android.domain.PermissionMode
import com.tapmyagent.android.domain.PermissionPreferences
import com.tapmyagent.android.domain.PermissionSelection
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal class PermissionStore(private val data: DataStore<Preferences>) {
    private fun prefix(server: String) = "permissions:$server:"
    private fun key(server: String, thread: String?) =
        stringPreferencesKey(prefix(server) + if (thread == null) "new" else "thread:$thread")

    private fun Preferences.mode(server: String, thread: String?): PermissionMode =
        this[key(server, thread)]?.let { name -> PermissionMode.entries.find { it.name == name } } ?: PermissionMode.INHERIT

    private fun Preferences.read(server: String, thread: String?) = PermissionPreferences(
        remembered = if (thread == null) PermissionMode.INHERIT else mode(server, thread),
        newTasks = mode(server, null),
    )

    fun observe(server: String, thread: String?) =
        data.data.map { it.read(server, thread) }.distinctUntilChanged()

    suspend fun save(server: String, thread: String?, choice: PermissionSelection): PermissionPreferences {
        val result = data.edit { values ->
            val prefs = choice.applyTo(values.read(server, thread))
            fun write(id: String?, mode: PermissionMode) {
                val target = key(server, id)
                if (mode == PermissionMode.INHERIT) values.remove(target) else values[target] = mode.name
            }
            if (thread != null) write(thread, prefs.remembered)
            if (choice.changeDefault) write(null, prefs.newTasks)
        }
        return result.read(server, thread)
    }

    suspend fun clearThread(server: String, thread: String) {
        data.edit { it.remove(key(server, thread)) }
    }

    fun clearServer(values: MutablePreferences, server: String) {
        values.asMap().keys.map { it.name }.filter { it.startsWith(prefix(server)) }
            .forEach { values.remove(stringPreferencesKey(it)) }
    }
}
