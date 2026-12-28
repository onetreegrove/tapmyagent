package com.hebo.codex.ui.agy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AgyTest {
    private val raw = """{"protocol":1,"cwd":"/code","session":"abc","permissions":[],"running":false,"busy":false,
        "receipt":"","stopped":false,"error":"","items":[],"sessions":[{"id":"saved","title":"a","updated":""}],
        "choices":[{"id":"mode","current":"default","values":[{"value":"plan","name":"Plan"}]}]}"""
    private val session = decodeAgy(raw)
    private fun invalid(action: () -> Unit) {
        assertTrue(runCatching(action).isFailure)
    }

    @Test fun rejectsUnknownBridgeAndWrongDirectory() {
        invalid { decodeAgy(raw.replace("protocol\":1","protocol\":3")) }
        invalid { decodeAgy(raw.replace("/code","relative")) }
        invalid { decodeAgy("""{"jsonrpc":"2.0"}""") }
    }

    @Test fun requestsUseServerSessionAndPreserveText() {
        val body = "line 1\n\"你好\""
        val cmd = Json.parseToJsonElement(session.command("send",value=body,receipt="token")).jsonObject
        assertEquals(body, cmd["text"]?.jsonPrimitive?.content)
        assertEquals("abc", cmd["session"]?.jsonPrimitive?.content)
        assertEquals("token", cmd["receipt"]?.jsonPrimitive?.content)
        assertNull(cmd["cwd"])
        invalid { session.command("send", value=" ",receipt="token") }
        invalid { session.command("send", value="x".repeat(20001),receipt="token") }
        invalid { session.copy(session="").command("send",value=body,receipt="token") }
    }

    @Test fun optionsAndSessionsMustComeFromBridge() {
        session.command("choose","mode","plan")
        session.command("load",value="saved")
        invalid { session.command("choose","mode","auto") }
        invalid { session.command("load",value="external") }
        invalid { session.command("execute") }
        invalid { session.copy(busy=true).command("new") }
        invalid { session.copy(stopped=true).command("new") }
    }

    @Test fun liveTurnRejectsReplacementOrStaleApprovals() {
        val turn = session.copy(running=true,permissions=listOf(AgyPermission("p","write","",listOf(
            AgyDecision("deny","reject_once","拒绝")))))
        turn.command("cancel")
        turn.command("permission","p","deny")
        invalid { turn.command("new") }
        invalid { turn.command("load",value="saved") }
        invalid { turn.command("permission","stale","deny") }
        invalid { turn.command("permission","p","accept") }
        invalid { session.command("cancel") }
    }
}
