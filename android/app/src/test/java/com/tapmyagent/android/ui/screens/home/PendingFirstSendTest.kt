package com.tapmyagent.android.ui.screens.home

import com.tapmyagent.android.domain.ThreadOptions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingFirstSendTest {
    private val draft = NewTaskUiState(serverId = "mac", cwd = "/projectA", options = ThreadOptions(model = "m1"))
    private val pending = PendingFirstSend("mac", draft.cwd, draft.options, "跑测试", "first")

    @Test
    fun retryOnlyMatchesTheOriginalProjectAndOptions() {
        assertTrue(pending.matches(draft, "跑测试"))
        assertFalse(pending.matches(draft.copy(projectId = "same-root"), "跑测试"))
        assertFalse(pending.matches(draft.copy(cwd = "/projectB"), "跑测试"))
        assertFalse(pending.matches(draft.copy(serverId = "other"), "跑测试"))
        assertFalse(pending.matches(draft.copy(options = ThreadOptions(model = "m2")), "跑测试"))
        assertFalse(pending.matches(draft, "另一条"))
        assertFalse(pending.matches(draft, null))
    }

    @Test
    fun regularDraftAfterMigrationFailureCannotReuseThreadInAnotherDirectory() {
        val regular = pending.copy(quickPhrase = null)
        assertTrue(regular.matches(draft, null))
        assertFalse(regular.matches(draft.copy(cwd = "/projectB"), null))
    }
}
