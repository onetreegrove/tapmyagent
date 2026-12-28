package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.ProtocolMapper
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AgyAdapterTest {
    @Test fun codexRemainsDefault() {
        val server = ServerProfile("id","Mac","wss://localhost",ServerAuthentication.CAPABILITY_TOKEN)
        assertEquals(Engine.CODEX,server.engine)
        assertEquals(Engine.AGY,server.copy(engine=Engine.AGY).engine)
    }

    @Test fun desktopOnlyUsesSupportedMethods() {
        assertTrue(Engine.AGY.supportsRequest("thread/resume"))
        assertTrue(Engine.AGY.supportsRequest("agy/receipt"))
        assertFalse(Engine.AGY.supportsRequest("turn/start"))
        assertFalse(Engine.AGY.supportsRequest("thread/shellCommand"))
        assertFalse(Engine.CODEX.supportsRequest("agy/continue"))
    }

    @Test fun approvalDoesNotOfferBroaderAccess() {
        val args = Json.parseToJsonElement("""{"threadId":"t","turnId":"turn","itemId":"tool","availableDecisions":["decline","cancel"]}""")
        val pending = ProtocolMapper.pendingServerRequest("item/commandExecution/requestApproval",args.jsonObject,"r",0)
        assertEquals(listOf(ApprovalDecision.DECLINE, ApprovalDecision.CANCEL),(pending as PendingServerRequest.Approval).decisions)
    }

    @Test fun nativeHistoryMapsToExistingProjectAndTaskCenter() {
        val raw = Json.parseToJsonElement("""{"id":"s","sessionId":"s","name":"task","cwd":"/work/a","preview":"",
        "createdAt":1,"updatedAt":2,"historyMode":"paginated","status":{"type":"active","activeFlags":["waitingOnApproval"]}}""")
        val t=ProtocolMapper.threadSummary(raw.jsonObject)
        assertEquals("a",groupRecentProjects(listOf(t)).single().name)
        assertEquals(TaskGroup.APPROVAL,t.taskGroup(null))
    }
}
