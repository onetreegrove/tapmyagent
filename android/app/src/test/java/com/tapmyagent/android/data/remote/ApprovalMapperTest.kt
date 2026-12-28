package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.ApprovalDecision
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalMapperTest {
    @Test fun preservesExactChoicesInWireOrder() {
        val params = Json.parseToJsonElement("""{
            "availableDecisions": [
                "decline",
                {"applyNetworkPolicyAmendment":{"network_policy_amendment":{"host":"example.test","action":"deny"}}},
                {"acceptWithExecpolicyAmendment":{"execpolicy_amendment":["git","status"]}},
                "cancel"
            ], "proposedExecpolicyAmendment":["git"]
        }""").jsonObject
        assertEquals(params.getValue("availableDecisions").jsonArray,
            approvalChoices(params).map { approvalResponse(it).getValue("decision") })
    }

    @Test fun explicitEmptyUnknownAndHumanCheckpointNeverExpandPermissions() {
        fun choices(json: String) = approvalChoices(Json.parseToJsonElement(json).jsonObject)
        assertTrue(choices("""{"availableDecisions":[]}""").isEmpty())
        assertTrue(choices("""{"availableDecisions":["unknown"]}""").isEmpty())
        assertEquals(listOf(ApprovalDecision.DECLINE), choices(
            """{"kind":"humanCommand","availableDecisions":["acceptForSession","decline"]}"""))
    }
}
