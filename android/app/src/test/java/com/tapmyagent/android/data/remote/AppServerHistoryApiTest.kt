package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.PermissionMode
import com.tapmyagent.android.domain.ThreadOptions
import com.tapmyagent.android.domain.TurnOptions
import com.tapmyagent.android.domain.UserInputPart
import com.tapmyagent.android.domain.withMode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class AppServerHistoryApiTest {
    @Test
    fun resumeAndOlderTurnsRequestSummariesWhileDetailsUseItemPagination() = runTest {
        val requests = mutableListOf<JsonObject>()
        val connection = AppServerConnection(
            webSocketFactory = AppServerWebSocketFactory { listener ->
                object : AppServerWebSocket {
                    override fun start() = listener.onOpen(this)

                    override fun setResponseTimeout(timeoutMillis: Long) = Unit

                    override fun send(text: String): Boolean {
                        val request = Json.parseToJsonElement(text).jsonObject
                        val result = when (request.requiredString("method")) {
                            "initialized" -> return true
                            "initialize" -> json(
                                """{"userAgent":"test","codexHome":"/tmp/codex","platformFamily":"unix","platformOs":"linux"}""",
                            )
                            else -> {
                                requests += request
                                json("{}")
                            }
                        }
                        listener.onMessage(this, buildJsonObject {
                            put("id", requireNotNull(request["id"]))
                            put("result", result)
                        }.toString())
                        return true
                    }

                    override fun close(code: Int, reason: String): Boolean = true

                    override fun cancel() = Unit
                }
            },
            json = Json,
            connectTimeoutMillis = 1_000,
            parentContext = coroutineContext,
        )

        try {
            connection.connect()
            val api = AppServerApi(connection)

            api.resumeThread("thread-1")
            api.listThreadTurns("thread-1", cursor = "older-turns")
            api.listThreadItems("thread-1", "turn-1", cursor = "next-items")

            assertEquals(
                listOf("thread/resume", "thread/turns/list", "thread/items/list"),
                requests.map { it.requiredString("method") },
            )
            assertEquals(
                json("""{"threadId":"thread-1","excludeTurns":true,"initialTurnsPage":{"limit":25,"sortDirection":"desc","itemsView":"summary"}}"""),
                requests[0].requiredObject("params"),
            )
            assertEquals(
                json("""{"threadId":"thread-1","cursor":"older-turns","limit":25,"sortDirection":"desc","itemsView":"summary"}"""),
                requests[1].requiredObject("params"),
            )
            assertEquals(
                json("""{"threadId":"thread-1","turnId":"turn-1","limit":100,"sortDirection":"asc","cursor":"next-items"}"""),
                requests[2].requiredObject("params"),
            )
            api.loadedThreads("next")
            api.listThreads(includedThreadIds = listOf("a", "b"))
            assertEquals("thread/loaded/list", requests[3].requiredString("method"))
            assertEquals(json("""{"limit":100,"cursor":"next"}"""), requests[3].requiredObject("params"))
            assertEquals("thread/list", requests[4].requiredString("method"))
            assertEquals(Json.parseToJsonElement("""["a","b"]"""),
                requests[4].requiredObject("params")["includedThreadIds"])
            for ((mode, expected) in mapOf(
                PermissionMode.READ_ONLY to listOf("read-only", "readOnly", "never", "user"),
                PermissionMode.MANUAL to listOf("workspace-write", "workspaceWrite", "on-request", "user"),
                PermissionMode.AUTO to listOf("workspace-write", "workspaceWrite", "on-request", "auto_review"),
                PermissionMode.PROJECT to listOf("workspace-write", "workspaceWrite", "never", "user"),
                PermissionMode.FULL to listOf("danger-full-access", "dangerFullAccess", "never", "user"),
            )) {
                api.startThread("/tmp", ThreadOptions().withMode(mode))
                val thread = requests.last().requiredObject("params")
                api.startTurn("thread", "client", listOf(UserInputPart.Text("hi")), TurnOptions().withMode(mode))
                val turn = requests.last().requiredObject("params")
                assertEquals(expected[0], thread.requiredString("sandbox"))
                assertEquals(expected[1], turn.requiredObject("sandboxPolicy").requiredString("type"))
                for (params in listOf(thread, turn)) {
                    assertEquals(expected[2], params.requiredString("approvalPolicy"))
                    assertEquals(expected[3], params.requiredString("approvalsReviewer"))
                }
            }
            api.steerTurn("thread", "turn", "client", listOf(UserInputPart.Text("more")))
            val steer = requests.last().requiredObject("params")
            assertEquals(emptySet<String>(), steer.keys.intersect(setOf("approvalPolicy", "sandboxPolicy", "approvalsReviewer")))
        } finally {
            connection.close()
        }
    }

    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
}
