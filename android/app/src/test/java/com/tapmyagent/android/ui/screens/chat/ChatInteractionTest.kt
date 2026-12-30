package com.tapmyagent.android.ui.screens.chat

import org.junit.Assert.*
import org.junit.Test

class ChatInteractionTest {
    @Test fun restoredSelectionWaitsForSnapshotAndNeverAutoOpensWhenDismissed() {
        assertEquals("b", reconcileRequestSelection("b", true, emptyList()))
        assertEquals("b", reconcileRequestSelection("b", false, listOf("a","b")))
        assertEquals("a", reconcileRequestSelection("b", false, listOf("a")))
        assertNull(reconcileRequestSelection(null, false, listOf("a")))
        assertNull(reconcileRequestSelection("a", false, emptyList()))
    }

    @Test fun failedSendQuickPhraseAndNewEditsKeepDraft() {
        val sent = ChatDraft("old", inputRevision = "r")
        val edited = sent.copy(message = "new")
        assertSame(sent, sent.afterDesktopEnqueue(sent, false, false))
        assertSame(sent, sent.afterDesktopEnqueue(sent, true, true))
        assertSame(edited, edited.afterDesktopEnqueue(sent, false, true))
        assertEquals(ChatDraft(), sent.afterDesktopEnqueue(sent, false, true))
    }
}
