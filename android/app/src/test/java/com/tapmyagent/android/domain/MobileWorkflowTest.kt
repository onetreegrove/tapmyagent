package com.tapmyagent.android.domain

import com.tapmyagent.android.TaskAlert
import com.tapmyagent.android.alertType
import com.tapmyagent.android.data.remote.ThreadTurnPage
import com.tapmyagent.android.ui.screens.home.NewTaskUiState
import com.tapmyagent.android.ui.screens.home.restoreProjectDraft
import com.tapmyagent.android.ui.screens.home.storedProjectDraft
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MobileWorkflowTest {
    private val key = projectDraftKey("mac", "wss://one", "/repo")
    private val editor = NewTaskUiState(
        serverId = "mac", message = "work", cwd = "/repo",
        attachments = listOf(DraftAttachment("img", UserInputPart.Image("data:image/png;base64,AAAA"))),
        options = ThreadOptions(model = "m", configJson = """{"other":1}""").withMode(PermissionMode.AUTO),
    )
    private val task = ThreadSummary("one", "s", "title", "", "/repo", 1, 1, 1,
        ThreadRuntimeStatus.ACTIVE, ThreadHistoryMode.PAGINATED)

    @Test fun projectDraftIsolationIncludesEndpoint() {
        assertEquals(key, projectDraftKey("mac", "wss://one", "/repo "))
        assertNotEquals(key, projectDraftKey("mac", "wss://one", "/other"))
        assertNotEquals(key, projectDraftKey("mac", "wss://two", "/repo"))
        assertNotEquals(key, projectDraftKey("other", "wss://one", "/repo"))
        assertNotEquals(key, DraftKey("mac", DraftTarget.Thread(key.target.id)))
    }

    @Test fun draftRestoresOptionsAndAttachmentsForSameProjectOnly() {
        val saved = editor.storedProjectDraft(key)
        assertEquals(key, saved.key)
        val fresh = NewTaskUiState(serverId = "mac", cwd = "/repo")
        val next = fresh.restoreProjectDraft(saved, "wss://one")
        assertEquals(editor.message, next.message)
        assertEquals(editor.attachments, next.attachments)
        assertEquals(editor.options, next.options)
        assertThrows(IllegalArgumentException::class.java) { fresh.copy(cwd = "/other").restoreProjectDraft(saved, "wss://one") }
        assertThrows(IllegalArgumentException::class.java) { fresh.copy(serverId = "x").restoreProjectDraft(saved, "wss://one") }
    }

    @Test fun nativeProjectUsesStableIdentityAndChecksTheOldDraftAgainstItsOwnRoot() {
        val endpoint = "wss://one"
        val native = projectDraftKey("mac", endpoint, "/repo", "project-a")
        assertEquals(native, projectDraftKey("mac", endpoint, "/new", "project-a"))
        val legacy = java.util.UUID.nameUUIDFromBytes("wss://one\u0000/repo\u0000project-a".toByteArray())
        val old = DraftKey("mac", DraftTarget.NewTask(legacy.toString()))
        for (id in listOf(old, native)) {
            val saved = editor.storedProjectDraft(id)
            val target = NewTaskUiState(serverId = "mac", cwd = "/new", projectId = "project-a")
            val restored = target.restoreProjectDraft(saved, endpoint)
            assertEquals("/new", restored.cwd)
            assertEquals(editor.attachments, restored.attachments)
            val edited = restored.copy(message = "edited").storedProjectDraft(id)
            assertTrue(edited.key.matchesProject(endpoint, edited.cwd, "project-a"))
            assertFalse(edited.key.matchesProject(endpoint, edited.cwd, "project-b"))
            assertThrows(IllegalArgumentException::class.java) { target.restoreProjectDraft(saved, "wss://two") }
            assertThrows(IllegalArgumentException::class.java) {
                target.copy(projectId = "project-b").restoreProjectDraft(saved, endpoint)
            }
        }
    }

    @Test fun recoveringAnOrphanRequiresAProjectAndKeepsAttachmentsAndSafePermissions() {
        val saved = editor.copy(options = editor.options.withMode(PermissionMode.FULL)).storedProjectDraft(key)
        val empty = NewTaskUiState(serverId = "mac")
        val restored = empty.restoreProjectDraft(saved, "wss://one", recovery = true)
        assertTrue(restored.cwd.isBlank())
        assertEquals(editor.message, restored.message)
        assertEquals(editor.attachments, restored.attachments)
        assertEquals(PermissionMode.MANUAL, restored.options.permissionLabel().mode)
        assertTrue(restored.draftNotice.orEmpty().contains("重新选择项目"))
        assertThrows(IllegalArgumentException::class.java) { editor.restoreProjectDraft(saved, "wss://one", recovery = true) }
        assertThrows(IllegalArgumentException::class.java) {
            empty.copy(serverId = "other").restoreProjectDraft(saved, "wss://one", recovery = true)
        }
    }

    @Test fun restoredProjectDraftNeverReappliesFullAccess() {
        listOf(editor.options.withMode(PermissionMode.FULL),
            ThreadOptions(configJson = """{"sandbox_mode":"danger-full-access"}""")).forEach { options ->
            val next = editor.restoreProjectDraft(editor.copy(options = options).storedProjectDraft(key), "wss://one")
            assertEquals(PermissionMode.MANUAL, next.options.permissionLabel().mode)
            assertTrue(next.draftNotice.orEmpty().contains("手动审批"))
        }
    }

    @Test fun pinsDoNotReorderUrgentGroupsOrResurrectOldErrors() {
        val other = task.copy(id = "two", updatedAt = 20, recencyAt = 20)
        val waiting = task.copy(id = "a", activeFlags = setOf(ThreadActiveFlag.WAITING_APPROVAL))
        val groups = taskGroups(listOf(other, task, waiting), mapOf("one" to ThreadAttentionState(ThreadAttention.FAILED, 1)),
            setOf("one"))
        assertEquals(listOf(TaskGroup.APPROVAL, TaskGroup.RUNNING), groups.keys.toList())
        assertEquals(listOf(task, other), groups[TaskGroup.RUNNING])
    }

    @Test fun elapsedTimeStartsAtObservationAndResetsOnTransitionOrRemoval() {
        val tracker = TaskObservation()
        val running = mapOf(TaskGroup.RUNNING to listOf(task))
        val waiting = mapOf(TaskGroup.INPUT to listOf(task))
        assertEquals(0L, tracker.update(running, 123L)["one"])
        assertEquals(2L, tracker.update(running, 120123L)["one"])
        assertEquals(0L, tracker.update(waiting, 200000L)["one"])
        assertTrue(tracker.update(emptyMap(), 300000L).isEmpty())
        assertEquals(0L, tracker.update(waiting, 400000L)["one"])
    }

    @Test fun notificationsSeparateApprovalQuestionsResultsAndFailures() {
        val base = ConversationNotification("mac", "thread", "title", "message", ThreadAttention.NEEDS_INPUT)
        assertEquals(TaskAlert.INPUT, base.alertType())
        assertEquals(TaskAlert.APPROVAL, base.copy(approval = true).alertType())
        assertEquals(TaskAlert.FAILED, base.copy(attention = ThreadAttention.FAILED).alertType())
        assertFalse(base.copy(attention = ThreadAttention.READY).alertType().urgent)
        assertEquals(4, TaskAlert.entries.map { it.id }.distinct().size)
    }

    @Test fun diagnosticsDoNotEchoSecretsOrGuessAuthenticationForTimeouts() {
        val auth = diagnosticHint(UserFacingError("error", "401 token secret"))
        assertFalse(auth.contains("secret"))
        assertTrue(auth.contains("令牌"))
        assertTrue(diagnosticHint(UserFacingError("连接超时")).contains("VPN"))
        assertTrue(diagnosticHint(UserFacingError("SSL handshake")).contains("证书"))
        assertTrue(diagnosticHint(UserFacingError("unknownhost")).contains("DNS"))
        assertTrue(diagnosticHint(UserFacingError("ECONNREFUSED")).contains("端口"))
    }

    @Test fun recoversPreviouslySentMessageFromLaterPage() = runTest {
        val message = ConversationItem.UserMessage("item", "t", emptyList(), "client")
        val seen = mutableListOf<String?>()
        val found = findReceipt("client") { cursor ->
            seen.add(cursor)
            if (cursor == null) ThreadTurnPage(emptyList(), "older")
            else ThreadTurnPage(listOf(ConversationTurn("t", ConversationTurnStatus.COMPLETED, listOf(message))), "stop")
        }
        assertTrue(found)
        assertEquals(listOf(null, "older"), seen)
    }

    @Test fun offlineRecoveryRequiresMatchingTerminalTurn() {
        val sent = ConversationTurn("sent", ConversationTurnStatus.IN_PROGRESS)
        val other = ConversationTurn("other", ConversationTurnStatus.COMPLETED)
        assertNull(resolvedWatch("sent", listOf(other)))
        assertNull(resolvedWatch("sent", listOf(other, sent)))
        for (status in listOf(ConversationTurnStatus.FAILED, ConversationTurnStatus.COMPLETED, ConversationTurnStatus.INTERRUPTED)) {
            assertEquals(status, resolvedWatch("sent", listOf(other, sent.copy(status = status))))
        }
    }

    @Test fun paginationHasBoundAndRejectsStuckCursors() = runTest {
        var count = 0
        assertFalse(findReceipt("id") { ThreadTurnPage(emptyList(), (++count).toString()) })
        assertEquals(8, count)
        assertTrue(runCatching { findReceipt("id") { ThreadTurnPage(emptyList(), "repeat") } }
            .exceptionOrNull() is IllegalArgumentException)
    }
}
