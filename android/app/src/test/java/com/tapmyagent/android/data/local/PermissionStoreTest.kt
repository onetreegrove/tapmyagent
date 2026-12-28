package com.tapmyagent.android.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.tapmyagent.android.domain.PermissionMode.*
import com.tapmyagent.android.domain.PermissionPreferences
import com.tapmyagent.android.domain.PermissionSelection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionStoreTest {
    private val data = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test fun remembersOnlyTheSelectedScopeAfterReopening() = runTest {
        val store = PermissionStore(data)
        store.save("a", "one", PermissionSelection(AUTO, true, false))
        store.save("a", null, PermissionSelection(PROJECT, false, true))
        val again = PermissionStore(data)
        assertEquals(PermissionPreferences(AUTO, PROJECT), again.observe("a", "one").first())
        assertEquals(PermissionPreferences(INHERIT, PROJECT), again.observe("a", "two").first())
        assertEquals(PermissionPreferences(), again.observe("b", "one").first())
        again.save("a", "one", PermissionSelection(READ_ONLY, false, false))
        assertEquals(PermissionPreferences(INHERIT, PROJECT), again.observe("a", "one").first())
        again.save("a", null, PermissionSelection(INHERIT, false, true))
        assertEquals(PermissionPreferences(), again.observe("a", "one").first())
    }

    @Test fun clearingServerOrThreadDoesNotAffectAnotherServer() = runTest {
        val store = PermissionStore(data)
        for (id in listOf("mac", "mac-2")) store.save(id, "one", PermissionSelection(FULL, true, true))
        store.clearThread("mac", "one")
        assertEquals(PermissionPreferences(INHERIT, FULL), store.observe("mac", "one").first())
        data.edit { store.clearServer(it, "mac") }
        assertEquals(PermissionPreferences(), store.observe("mac", "one").first())
        assertEquals(PermissionPreferences(FULL, FULL), store.observe("mac-2", "one").first())
    }
}
