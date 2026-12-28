package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.ProtocolMapper
import com.tapmyagent.android.data.local.selectTarget
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class EngineCatalogTest {
    private fun catalog(ids: String) = Json.parseToJsonElement("""{"engines":[${ids.split(",").joinToString { id ->
        """{"id":"$id","name":"Demo","protocol":"agent-v1","status":"online","capabilities":["thread.list","activity.groups","activity.snapshots","message.receipt","extra"]}"""
    }}]}""").jsonObject.engineList()

    @Test fun arbitraryEnginesHaveIsolatedStableScopes() {
        val engines = catalog("agent-a,agent-b")
        val host = GatewayProfile("host", "Lab", "wss://lab:9443", "device", null, engines)
        val targets = host.targets
        assertNotEquals(targets.first().id, targets.last().id)
        assertNotEquals(targets.first().id, host.copy(id="other").targets.first().id)
        assertEquals(targets.first().id, host.copy(engines=engines.reversed()).targets.last().id)
        assertEquals("wss://lab:9443/engines/agent-a", targets.first().webSocketUrl)
        assertTrue(runCatching { catalog("a,a") }.isFailure)
        assertTrue(runCatching { catalog("../gateway") }.isFailure)
    }

    @Test fun requestsUseOnlyAdvertisedCapabilities() {
        val engine = catalog("unfamiliar").single()
        val caps = engine.capabilities
        assertTrue(caps.supportsRequest("thread/resume"))
        assertTrue(caps.supportsRequest("message/receipt"))
        assertFalse(caps.supportsRequest("message/submit"))
        assertFalse(caps.supportsRequest("project/list"))
        assertTrue(caps.supportsRequest("activity/list"))
        assertFalse(caps.supportsRequest("turn/start"))
        assertFalse(caps.supportsRequest("thread/shellCommand"))
        assertFalse(engine.copy(protocol="agent-v2").available)
        assertFalse(engine.copy(status="offline").available)
    }

    @Test fun waitForCompatibleLiveCatalogAfterUpgradingAnOlderGateway() {
        val engine = catalog("agent").single()
        assertFalse(engine.copy(features = engine.features - "activity.groups").available)
        val cached = engine.copy(features = engine.features - "activity.snapshots")
        val host = GatewayProfile("host", "Lab", "wss://lab", "device", null, listOf(cached))
        assertFalse(cached.available)
        assertNull(selectTarget(listOf(host), "host.agent"))
        assertEquals("host.agent", selectTarget(listOf(host.copy(engines = listOf(engine))), "host.agent"))
    }

    @Test fun activeEngineSelectionHandlesEmptyOfflineAndRemovedTargets() {
        val engines = catalog("a,b,c")
        val host = GatewayProfile("first", "Lab", "wss://lab", "device", null, engines)
        val next = host.copy(id = "second")
        assertNull(selectTarget(listOf(host.copy(engines = emptyList())), null))
        assertNull(selectTarget(listOf(host.copy(engines = engines.map { it.copy(status="offline") })), null))
        assertEquals("first.c", selectTarget(listOf(host), "first.c"))
        assertEquals("first.b", selectTarget(listOf(host.copy(engines = engines.drop(1)), next), "first.a"))
        assertEquals("second.a", selectTarget(listOf(next), "first.a"))
        assertEquals("first.b", selectTarget(listOf(host.copy(engines = listOf(
            engines[0].copy(status="history"), engines[1]))), null))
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
        assertEquals("a",projectName(t.cwd))
        assertEquals(TaskGroup.APPROVAL,t.taskGroup(null))
    }
}
