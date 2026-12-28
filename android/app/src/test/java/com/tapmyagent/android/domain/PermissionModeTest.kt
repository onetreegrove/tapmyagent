package com.tapmyagent.android.domain

import com.tapmyagent.android.ui.screens.chat.ChatDraft
import com.tapmyagent.android.ui.screens.chat.ChatUiState
import com.tapmyagent.android.ui.screens.chat.afterSend
import com.tapmyagent.android.ui.screens.chat.refreshedDraft
import com.tapmyagent.android.ui.screens.chat.toChatDraft
import org.junit.Assert.*
import org.junit.Test

class PermissionModeTest {
    private val thread = ConversationState("s", "mac", "t", "task", "/repo", model = "model")

    @Test fun knownModesRoundTripAndRetainModel() {
        for (mode in PermissionMode.entries) {
            val next = TurnOptions(model = "m", reasoningEffort = "high").withMode(mode)
            assertEquals(mode, next.permissionLabel().mode)
            assertEquals("m", next.model)
            assertEquals("high", next.reasoningEffort)
            val new = ThreadOptions(model = "m", configJson = "{}").withMode(mode)
            assertEquals(mode, new.permissionLabel().mode)
            assertEquals("{}", new.configJson)
            assertEquals("m", new.model)
            if (mode != PermissionMode.INHERIT) {
                val current = thread.afterAcceptedOptions(next)
                assertEquals(mode, current.permissionLabel().mode)
                assertEquals(current, current.afterAcceptedOptions(TurnOptions()))
            }
        }
    }

    @Test fun explicitPresetReplacesPermissionOverridesInAdvancedConfigOnly() {
        val custom = ThreadOptions(configJson = """{"sandbox_mode":"danger-full-access","approval_policy":"never","other":1}""")
        assertTrue(custom.permissionLabel().danger)
        val limited = custom.withMode(PermissionMode.MANUAL)
        assertEquals("""{"other":1}""", limited.configJson)
        assertEquals(PermissionMode.MANUAL, limited.permissionLabel().mode)
    }

    @Test fun switchingToProjectDropsExtendedSandboxAccess() {
        val custom = TurnOptions(sandboxWritableRoots = listOf("/private"), sandboxNetworkAccess = true)
        val limited = custom.withMode(PermissionMode.PROJECT)
        assertFalse(limited.sandboxNetworkAccess)
        assertTrue(limited.sandboxWritableRoots.isEmpty())
        assertEquals(ApprovalPolicy.NEVER, limited.approvalPolicy)
        assertEquals(SandboxMode.WORKSPACE_WRITE, limited.sandboxMode)
        assertFalse(limited.permissionLabel().danger)
    }

    @Test fun classifiesServerSnapshotsAndCustomRestrictions() {
        val active = thread.copy(approvalPolicy = "on-request", approvalsReviewer = "auto_review",
            sandbox = """{"type":"workspaceWrite","writableRoots":[],"networkAccess":false}""")
        assertEquals(PermissionMode.AUTO, active.permissionLabel().mode)
        assertNull(active.copy(sandbox = """{"type":"workspaceWrite","networkAccess":true}""").permissionLabel().mode)
        val danger = active.copy(sandbox = """{"type":"dangerFullAccess"}""")
        assertTrue(danger.permissionLabel().danger)
        assertNull(danger.permissionLabel().mode)
        assertEquals(PermissionMode.FULL, danger.copy(approvalPolicy = "never").permissionLabel().mode)
        assertFalse(danger.asLockedSnapshot(1).permissionLabel().danger)
        assertEquals("权限未知", thread.permissionLabel().text)
        assertNull(thread.copy(sandbox = """{"type":{}}""").permissionLabel().mode)
    }

    @Test fun onlyNewTurnsConsumeTheSelectedOptions() {
        val draft = ChatDraft(message = "draft", options = TurnOptions().withMode(PermissionMode.FULL))
        val state = ChatUiState(conversation = thread, draft = draft, permissions = PermissionPreferences(PermissionMode.AUTO))
        val queued = state.afterSend(newTurn = false, clearMessage = true)
        assertEquals("", queued.message)
        assertEquals(draft.options, queued.options)
        val quick = state.afterSend(newTurn = true, clearMessage = false)
        assertEquals("draft", quick.message)
        assertEquals(PermissionMode.AUTO, quick.options.permissionLabel().mode)
        val sent = state.copy(permissions = PermissionPreferences()).afterSend(newTurn = true, clearMessage = true)
        assertEquals("", sent.message)
        assertEquals(PermissionMode.INHERIT, sent.options.permissionLabel().mode)
    }

    @Test fun rememberedPermissionsDoNotOverwriteEditedDraft() {
        val prefs = PermissionPreferences(PermissionMode.MANUAL, PermissionMode.FULL)
        val data = ConversationDraft.Thread("s","t","task","message","/repo",
            TurnOptions().withMode(PermissionMode.READ_ONLY), emptyList(), 1, "r")
        val explicit = data.toChatDraft(thread, prefs.remembered)
        assertEquals(PermissionMode.READ_ONLY, explicit.options.permissionLabel().mode)
        val inherited = data.copy(useConversationDefaults = true).toChatDraft(thread, prefs.remembered)
        assertEquals(PermissionMode.MANUAL, inherited.options.permissionLabel().mode)
        val state = ChatUiState(draft = ChatDraft(message = "text"), permissions = prefs)
        assertEquals(PermissionMode.MANUAL, state.refreshedDraft(thread, false).options.permissionLabel().mode)
        assertEquals("text", state.refreshedDraft(thread, false).message)
        assertEquals(state.draft, state.refreshedDraft(thread, true))
    }
}
