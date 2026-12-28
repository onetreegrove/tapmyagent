package com.tapmyagent.android.ui.screens.chat

import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.ConversationDraft
import com.tapmyagent.android.domain.TurnOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRecoveryTest {
    private val conversation = ConversationState("s", "Mac", "t", "test", "/a", model = "new", reasoningEffort = "high")

    @Test
    fun reopenOnceWhenAVisibleFailedPageReconnects() {
        val failed = ChatUiState(isLoading = false)
        val connected = ConnectionStatus.Connected
        assertTrue(failed.shouldReopen(true, connected))
        assertFalse(failed.shouldReopen(false, connected))
        assertFalse(failed.shouldReopen(true, ConnectionStatus.Connecting))
        assertFalse(failed.copy(isLoading = true).shouldReopen(true, connected))
        assertFalse(failed.copy(conversation = conversation).shouldReopen(true, connected))
        assertFalse(failed.copy(connectionStatus = connected).shouldReopen(true, connected))
    }

    @Test
    fun restoredDraftDistinguishesInheritedFromExplicitOptions() {
        val stored = ConversationDraft.Thread(
            "s", "t", "test", "保留", "/a", TurnOptions(model = "old"), emptyList(), 1, "r",
        )
        assertEquals("old", stored.toChatDraft(conversation).options.model)
        val inherited = stored.copy(useConversationDefaults = true).toChatDraft(conversation)
        assertEquals("new", inherited.options.model)
        assertEquals("保留", inherited.message)
    }

    @Test
    fun followNewDefaultsWithoutOverwritingUserChoicesOrAnActiveSubmission() {
        val draft = ChatDraft(message = "保留这段话", options = TurnOptions(model = "chosen"))
        val state = ChatUiState(draft = draft)
        val updated = state.refreshedDraft(conversation, false)
        assertEquals("new", updated.options.model)
        assertEquals("high", updated.options.reasoningEffort)
        assertEquals(draft.message, updated.message)
        assertEquals(draft, state.refreshedDraft(conversation, true))
        assertEquals(draft, state.copy(isSendingDraft = true).refreshedDraft(conversation, false))
    }
}
