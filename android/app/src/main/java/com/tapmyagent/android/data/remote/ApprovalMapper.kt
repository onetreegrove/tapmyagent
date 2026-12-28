package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.ApprovalChoice
import com.tapmyagent.android.domain.ApprovalDecision
import com.tapmyagent.android.domain.ExecPolicyAmendment
import com.tapmyagent.android.domain.NetworkPolicyAmendment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun approvalChoices(params: JsonObject): List<ApprovalChoice> {
    val choices = when (val advertised = params["availableDecisions"]) {
        null, JsonNull -> buildList<ApprovalChoice> {
            addAll(ApprovalDecision.entries)
            ProtocolMapper.execPolicyAmendment(params["proposedExecpolicyAmendment"])?.let(::add)
            addAll(ProtocolMapper.networkPolicyAmendments(params["proposedNetworkPolicyAmendments"]))
        }
        is JsonArray -> advertised.mapNotNull(::parseChoice)
        else -> emptyList()
    }
    return if (params.optionalString("kind") == "humanCommand") {
        choices.filter { it is ApprovalDecision && it != ApprovalDecision.ACCEPT_FOR_SESSION }
    } else choices
}

private fun parseChoice(value: JsonElement): ApprovalChoice? {
    if (value is JsonPrimitive) return ApprovalDecision.entries.find { it.wireValue == value.content }
    if (value !is JsonObject || value.size != 1) return null
    val (type, body) = value.entries.single()
    if (body !is JsonObject || body.size != 1) return null
    return when (type) {
        "acceptWithExecpolicyAmendment" -> {
            val args = body["execpolicy_amendment"] as? JsonArray ?: return null
            if (args.isEmpty() || args.any { it !is JsonPrimitive || !it.isString }) return null
            ProtocolMapper.execPolicyAmendment(args)
        }
        "applyNetworkPolicyAmendment" -> {
            val rule = body["network_policy_amendment"] as? JsonObject ?: return null
            if ((rule["host"] as? JsonPrimitive)?.takeIf { it.isString }?.content.isNullOrBlank()) return null
            if ((rule["action"] as? JsonPrimitive)?.content !in listOf("allow", "deny")) return null
            ProtocolMapper.networkPolicyAmendments(JsonArray(listOf(rule))).single()
        }
        else -> null
    }
}

internal fun approvalResponse(choice: ApprovalChoice) = buildJsonObject {
    val decision = when (choice) {
        is ApprovalDecision -> JsonPrimitive(choice.wireValue)
        is ExecPolicyAmendment -> buildJsonObject {
            put("acceptWithExecpolicyAmendment", buildJsonObject {
                put("execpolicy_amendment", Json.parseToJsonElement(choice.responseJson))
            })
        }
        is NetworkPolicyAmendment -> buildJsonObject {
            put("applyNetworkPolicyAmendment", buildJsonObject {
                put("network_policy_amendment", Json.parseToJsonElement(choice.responseJson))
            })
        }
    }
    put("decision", decision)
}
