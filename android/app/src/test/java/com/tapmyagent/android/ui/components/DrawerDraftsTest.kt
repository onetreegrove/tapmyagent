package com.tapmyagent.android.ui.components

import com.tapmyagent.android.domain.DraftKey
import com.tapmyagent.android.domain.DraftSummary
import com.tapmyagent.android.domain.DraftTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerDraftsTest {
    @Test
    fun threadDraftsAreIndexedByConversation() {
        val threadDraft = draft(DraftTarget.Thread("thread-1"))
        val newTaskDraft = draft(DraftTarget.NewTask("draft-1"))

        assertEquals(
            mapOf("thread-1" to threadDraft),
            threadDraftsById(listOf(threadDraft, newTaskDraft)),
        )
    }

    @Test
    fun onlyDraftsConfirmedMissingFromFullCatalogAreListedSeparately() {
        val listed = draft(DraftTarget.Thread("thread-1"))
        val unlisted = draft(DraftTarget.Thread("thread-2"))

        assertEquals(
            listOf(unlisted),
            unlistedThreadDrafts(setOf("thread-2"), listOf(listed, unlisted)),
        )
    }

    @Test
    fun threadSelectionMatchesThreadAndServer() {
        assertTrue(
            isThreadSelected(
                "server-1",
                "thread-1",
                DrawerActiveTarget.Thread("server-1", "thread-1"),
            ),
        )
        assertFalse(
            isThreadSelected(
                "server-1",
                "thread-1",
                DrawerActiveTarget.Thread("server-2", "thread-1"),
            ),
        )
    }

    private fun draft(target: DraftTarget) = DraftSummary(
        key = DraftKey("server-1", target),
        preview = "待处理内容",
        contextTitle = "会话",
        cwd = "/workspace/app",
        attachmentCount = 0,
        updatedAtMillis = 1,
        revision = "revision-${target.id}",
    )
}
