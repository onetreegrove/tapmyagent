package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.FeatureArea
import com.tapmyagent.android.domain.FeatureKind
import com.tapmyagent.android.domain.inputResources
import com.tapmyagent.android.util.runSuspendCatching
import java.net.SocketTimeoutException
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal suspend fun AppServerConnection.connectTestRuntime() {
    connect()
    verifyEngine(com.tapmyagent.android.domain.Engine(
        "test", "Test", "agent-v1", "online",
        setOf("thread.list", "activity.groups", "activity.snapshots", "thread.create", "runtime.full", "model.select", "account.read"),
    ))
}

@OptIn(ExperimentalCoroutinesApi::class)
class AppServerConnectionTest {
    @Test
    fun projectSearchUsesNativeRankingAndOnlyCurrentRoot() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val api = StableFeatureApi(AppServerApi(fixture.connection))
            assertTrue(api.searchProject("", "src").isEmpty())
            val result = async { api.searchProject("/work", "src") }
            runCurrent()
            val request = fixture.socket.requests.single()
            assertEquals("fuzzyFileSearch", request.requiredString("method"))
            assertEquals(Json.parseToJsonElement("""{"roots":["/work"],"query":"src"}"""), request["params"])
            fixture.socket.respond(request, Json.parseToJsonElement("""
                {"files":[
                  {"path":"src","match_type":"directory","root":"/work","file_name":"src","score":3},
                  {"path":"/work/src/a.kt","match_type":"file","root":"/work","file_name":"a.kt","score":2}
                ]}
            """))
            assertEquals(listOf("src/", "src/a.kt"), result.await())
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun mentionsRequestOnlyInstalledResourcesAndKeepProjectAndThreadScope() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val api = StableFeatureApi(AppServerApi(fixture.connection))
            val result = async { api.inputResources('@', "/workspace/project", "thread-1", capabilities = inputCapabilities) }
            runCurrent()
            val requests = fixture.socket.requests.associateBy { it.requiredString("method") }
            assertEquals(setOf("app/installed", "plugin/installed"), requests.keys)
            assertEquals(2, fixture.socket.requests.size)
            val apps = requests.getValue("app/installed")
            val plugins = requests.getValue("plugin/installed")
            assertEquals(buildJsonObject { put("threadId", "thread-1") }, apps["params"])
            assertEquals(Json.parseToJsonElement("""{"cwds":["/workspace/project"]}"""), plugins["params"])
            fixture.socket.respond(plugins, Json.parseToJsonElement("""
                {"marketplaces":[{"name":"market","plugins":[
                    {"id":"p","name":"tools","enabled":true,"installed":true},
                    {"id":"off","name":"hidden","enabled":false,"installed":true},
                    {"id":"missing","name":"available","enabled":true,"installed":false}
                ]}]}
            """))
            fixture.socket.respond(apps, Json.parseToJsonElement("""
                {"apps":[
                    {"id":"a","runtimeName":"Notes","enabled":true,"callable":true},
                    {"id":"a","runtimeName":"Notes","enabled":true,"callable":true},
                    {"id":"b","runtimeName":null,"enabled":true,"callable":true},
                    {"id":"c","enabled":true,"callable":false},
                    {"id":"d","enabled":false,"callable":true}
                ]}
            """))
            val loaded = result.await()
            assertTrue(loaded.failed.isEmpty())
            assertEquals(listOf("Notes", "b", "tools"), loaded.entries.map { it.title })
            assertEquals(listOf("app://a", "app://b", "plugin://tools@market"),
                loaded.entries.map { it.metadata["mentionPath"] })
            assertEquals(ConnectionStatus.Connected, fixture.connection.status.value)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun newTaskMentionsKeepAppsWhenPluginDiscoveryFails() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val api = StableFeatureApi(AppServerApi(fixture.connection))
            val result = async { api.inputResources('@', null, capabilities = inputCapabilities) }
            runCurrent()
            val requests = fixture.socket.requests.associateBy { it.requiredString("method") }
            assertTrue(requests.values.all { it.requiredObject("params").isEmpty() })
            fixture.socket.respond(requests.getValue("app/installed"), Json.parseToJsonElement(
                """{"apps":[{"id":"one","enabled":true,"callable":true}]}"""))
            val id = requests.getValue("plugin/installed")["id"]
            fixture.socket.receive("""{"id":$id,"error":{"code":-32601,"message":"unsupported"}}""")
            val loaded = result.await()
            assertEquals(setOf(FeatureArea.PLUGINS), loaded.failed)
            assertEquals(FeatureKind.APP, loaded.entries.single().kind)
            assertEquals(ConnectionStatus.Connected, fixture.connection.status.value)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun switchingFromMentionToSkillCancelsOldResultsAndNeverLoadsMarketplace() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val api = StableFeatureApi(AppServerApi(fixture.connection))
            val old = async { api.inputResources('@', "/project", capabilities = inputCapabilities) }
            runCurrent()
            val late = fixture.socket.requests.toList()
            old.cancelAndJoin()
            val skill = async { api.inputResources('$', "/project", capabilities = inputCapabilities) }
            runCurrent()
            assertEquals(3, fixture.socket.requests.size)
            val request = fixture.socket.requests.last()
            assertEquals("skills/list", request.requiredString("method"))
            late.forEach { fixture.socket.respond(it, buildJsonObject {}) }
            fixture.socket.respond(request, Json.parseToJsonElement("""
                {"data":[{"cwd":"/project","skills":[
                    {"name":"build","path":"/project/build","enabled":true,"description":"Build"}
                ]}]}
            """))
            assertEquals("build", skill.await().entries.single().title)
            assertTrue(api.inputResources('/', null, capabilities = inputCapabilities).entries.isEmpty())
            assertEquals(3, fixture.socket.requests.size)
            assertEquals(ConnectionStatus.Connected, fixture.connection.status.value)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun healthyConnectionAndClientClosureAreSilentEvenWithManyEvents() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val collector = launch { fixture.connection.events.collect() }
            runCurrent()
            repeat(300) {
                fixture.socket.notifyEvent()
                runCurrent()
            }
            collector.cancelAndJoin()
        } finally {
            fixture.connection.close()
        }

        assertTrue(fixture.warnings.isEmpty())
    }

    @Test
    fun failureCallbacksProduceOneWarningWithoutNetworkExceptionContents() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val pendingRequest = async {
                runSuspendCatching { fixture.connection.request("thread/read") }
            }
            runCurrent()

            fixture.socket.fail(IOException("wss://sensitive-token@example.invalid/private"))
            fixture.socket.disconnect()
            assertTrue(pendingRequest.await().isFailure)

            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=websocket_failed phase=ready"))
            assertTrue(warning.contains("pending_requests=1"))
            assertTrue(warning.contains("error_types=ConnectionException>IOException"))
            assertFalse(warning.contains("sensitive"))
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun brokenLogWriterDoesNotPreventFailingPendingRequestsOrClosingSocket() = runTest {
        val fixture = ConnectionFixture(coroutineContext, logWarning = { error("logger unavailable") })
        try {
            fixture.connection.connectTestRuntime()
            val pendingRequest = async {
                runSuspendCatching { fixture.connection.request("thread/read") }
            }
            runCurrent()

            fixture.socket.fail(IOException("network unavailable"))

            assertTrue(pendingRequest.await().exceptionOrNull() is ConnectionException)
            assertTrue(fixture.connection.status.value is ConnectionStatus.Failed)
            assertTrue(fixture.socket.cancelled)
            assertEquals(0L, testScheduler.currentTime)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun activeConsumerDeliversBurstInOrderWhileResumeIsPending() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            fixture.connection.diagnostics.setPhase("restore")
            val events = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                fixture.connection.events.take(1025).toList()
            }
            val resume = async(start = CoroutineStart.UNDISPATCHED) { fixture.connection.request("thread/resume") }
            repeat(1024) {
                if (it == 500) {
                    fixture.socket.receive(
                        """{"id":91,"method":"item/commandExecution/requestApproval","params":{"threadId":"a"}}""",
                    )
                }
                val thread = if (it % 2 == 0) "a" else "b"
                fixture.socket.receive(
                    """{"method":"item/agentMessage/delta","params":{"threadId":"$thread","delta":"$it"}}""",
                )
            }
            fixture.socket.respond(fixture.socket.requests.single(), JsonNull)
            assertEquals(JsonNull, resume.await())
            val received = events.await()
            val approval = received.filterIsInstance<ServerEvent.Request>().single()
            assertEquals(approval, received[500])
            assertEquals("item/commandExecution/requestApproval", approval.method)
            val messages = received.filterIsInstance<ServerEvent.Notification>()
            assertEquals(List(1024) { it.toString() }, messages.map { it.params.requiredString("delta") })
            assertEquals(512, messages.count { it.params.requiredString("threadId") == "a" })
            assertTrue(fixture.connection.status.value is ConnectionStatus.Connected)
            assertTrue(fixture.warnings.isEmpty())
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun pausedCollectorDoesNotBlockRpcOrReorderApproval() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val samples = List(20) {
                val events = async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.connection.events.take(1025).toList()
                }
                val reply = async(start = CoroutineStart.UNDISPATCHED) { fixture.connection.request("thread/resume") }
                val start = System.nanoTime()
                repeat(1024) {
                    if (it == 700) fixture.socket.receive(
                        """{"id":91,"method":"item/commandExecution/requestApproval","params":{"threadId":"a"}}"""
                    )
                    fixture.socket.notifyEvent()
                }
                fixture.socket.respond(fixture.socket.requests.last(), JsonNull)
                assertEquals(JsonNull, reply.await())
                val elapsed = System.nanoTime() - start
                assertTrue(events.await()[700] is ServerEvent.Request)
                elapsed
            }.sorted()
            println("1024 paused events + RPC p95 ns=" + samples[18])
            assertTrue(fixture.warnings.isEmpty())
        } finally { fixture.connection.close() }
    }

    @Test
    fun restoreQueueOverflowReportsProgressAndInactiveConsumerOnce() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            fixture.connection.diagnostics.setPhase("restore")
            fixture.connection.diagnostics.restoreTotal = 2
            fixture.connection.diagnostics.restoreCompleted = 1
            repeat(257) { fixture.socket.notifyEvent() }
            fixture.socket.disconnect()
            fixture.socket.notifyEvent()

            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=event_queue_full phase=restore"))
            assertTrue(warning.contains("restore_completed=1 restore_total=2"))
            assertTrue(warning.contains("event_consumer_active=false"))
            assertTrue(warning.contains("events_received=257 events_delivered=0"))
            assertTrue(warning.contains("event_queue_capacity=256"))
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun invalidJsonLogsOnlyItsFailureCategoryAndExceptionTypes() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            fixture.socket.receive("{sensitive-conversation-text}")

            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=invalid_json"))
            assertTrue(warning.contains("error_types=ProtocolException>"))
            assertFalse(warning.contains("sensitive"))
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun connectionTimeoutDistinguishesTransportAndInitializationStages() = runTest {
        for (autoOpen in listOf(false, true)) {
            val fixture = ConnectionFixture(coroutineContext, autoOpen = autoOpen, autoInitialize = false)
            try {
                assertTrue(runSuspendCatching { fixture.connection.connectTestRuntime() }.isFailure)

                val warning = fixture.warnings.single()
                assertTrue(warning.contains("reason=connect_timeout"))
                assertTrue(warning.contains("phase=${if (autoOpen) "initialize" else "websocket"}"))
                assertTrue(warning.contains("timeout_ms=1000"))
            } finally {
                fixture.connection.close()
            }
        }
    }

    @Test
    fun rejectedHandshakeLogsStatusCodeWithoutHttpResponseContents() = runTest {
        val fixture = ConnectionFixture(coroutineContext, autoOpen = false)
        try {
            val connecting = async { runSuspendCatching { fixture.connection.connectTestRuntime() } }
            runCurrent()
            fixture.socket.fail(IOException("sensitive HTTP response"), statusCode = 401)
            assertTrue(connecting.await().isFailure)

            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=websocket_failed phase=websocket"))
            assertTrue(warning.contains("http_status=401"))
            assertFalse(warning.contains("sensitive"))
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun rejectedInitializationLogsRpcCodeOnceWithoutRpcErrorMessage() = runTest {
        val fixture = ConnectionFixture(coroutineContext, autoInitialize = false)
        try {
            val connecting = async { runSuspendCatching { fixture.connection.connectTestRuntime() } }
            runCurrent()
            fixture.socket.receive("""{"id":1,"error":{"code":-32602,"message":"sensitive RPC error"}}""")
            assertTrue(connecting.await().isFailure)

            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=initialize_failed phase=initialize"))
            assertTrue(warning.contains("rpc_code=-32602"))
            assertFalse(warning.contains("sensitive"))
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun requestTimeoutIsReportedAsFailureAndNextRequestCanSucceed() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            var reportedFailure: Throwable? = null

            val result = runSuspendCatching {
                fixture.connection.request("turn/start")
            }.onFailure { reportedFailure = it }

            assertTrue(result.isFailure)
            assertTrue(reportedFailure is SocketTimeoutException)
            assertEquals("请求超时：turn/start", reportedFailure?.message)
            assertEquals(30_000L, testScheduler.currentTime)
            assertEquals(ConnectionStatus.Connected, fixture.connection.status.value)
            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=request_timeout"))
            assertTrue(warning.contains("method=turn/start request_id=2 timeout_ms=30000"))

            val nextRequest = async { fixture.connection.request("thread/read") }
            runCurrent()
            fixture.socket.respond(fixture.socket.requests.first(), JsonPrimitive("late response"))
            runCurrent()
            assertFalse(nextRequest.isCompleted)

            fixture.socket.respond(fixture.socket.requests.last(), JsonNull)
            assertEquals(JsonNull, nextRequest.await())
            assertTrue(fixture.socket.responseTimeouts.isEmpty())
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun extendedRequestCanFinishAfterTheDefaultTimeoutAndRestoresHeartbeat() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val request = async {
                fixture.connection.request("turn/start", timeoutMillis = 600_000)
            }
            runCurrent()

            advanceTimeBy(45_000)
            runCurrent()

            assertFalse(request.isCompleted)
            assertEquals(listOf(600_000L), fixture.socket.responseTimeouts)
            fixture.socket.respond(fixture.socket.requests.single(), JsonPrimitive("accepted"))

            assertEquals(JsonPrimitive("accepted"), request.await())
            assertEquals(listOf(600_000L, DEFAULT_REQUEST_TIMEOUT_MILLIS), fixture.socket.responseTimeouts)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun heartbeatTracksLongestPendingRequestWithoutResettingForOrdinaryRequests() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val longestRequest = async {
                fixture.connection.request("turn/start", timeoutMillis = 600_000)
            }
            val shorterRequest = async {
                fixture.connection.request("turn/steer", timeoutMillis = 300_000)
            }
            val ordinaryRequest = async { fixture.connection.request("thread/read") }
            runCurrent()

            fixture.socket.respond(fixture.socket.requests.last(), JsonNull)
            ordinaryRequest.await()
            assertEquals(listOf(600_000L), fixture.socket.responseTimeouts)

            fixture.socket.respond(fixture.socket.requests.first(), JsonNull)
            longestRequest.await()
            assertEquals(listOf(600_000L, 300_000L), fixture.socket.responseTimeouts)

            shorterRequest.cancelAndJoin()
            assertEquals(listOf(600_000L, 300_000L, DEFAULT_REQUEST_TIMEOUT_MILLIS), fixture.socket.responseTimeouts)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun extendedRequestStillTimesOutAndRestoresHeartbeat() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()

            val result = runSuspendCatching {
                fixture.connection.request("turn/start", timeoutMillis = 600_000)
            }

            assertTrue(result.exceptionOrNull() is SocketTimeoutException)
            assertEquals(600_000L, testScheduler.currentTime)
            assertEquals(listOf(600_000L, DEFAULT_REQUEST_TIMEOUT_MILLIS), fixture.socket.responseTimeouts)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun outerTimeoutRemainsCancellationInsteadOfRequestFailure() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            var reportedFailure: Throwable? = null

            val result = withTimeoutOrNull(100) {
                runSuspendCatching {
                    fixture.connection.request("turn/start", timeoutMillis = 600_000)
                }.onFailure { reportedFailure = it }
                true
            }

            assertNull(result)
            assertNull(reportedFailure)
            assertTrue(fixture.warnings.isEmpty())
            assertEquals(100L, testScheduler.currentTime)
            assertEquals(ConnectionStatus.Connected, fixture.connection.status.value)
            assertEquals(listOf(600_000L, DEFAULT_REQUEST_TIMEOUT_MILLIS), fixture.socket.responseTimeouts)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun callerCancellationDoesNotReportRequestFailure() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            var reportedFailure: Throwable? = null
            val caller = launch {
                runSuspendCatching {
                    fixture.connection.request("turn/start", timeoutMillis = 600_000)
                }.onFailure { reportedFailure = it }
            }
            runCurrent()

            caller.cancelAndJoin()

            assertTrue(caller.isCancelled)
            assertNull(reportedFailure)
            assertTrue(fixture.warnings.isEmpty())
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(listOf(600_000L, DEFAULT_REQUEST_TIMEOUT_MILLIS), fixture.socket.responseTimeouts)
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun emptyCloseDuringHandshakeHasStageAndCode() = runTest {
        val fixture = ConnectionFixture(coroutineContext, autoOpen = false)
        try {
            val connecting = async { runSuspendCatching { fixture.connection.connect() } }
            runCurrent()
            fixture.socket.close(-1, "")
            val detail = connecting.await().exceptionOrNull()?.message.orEmpty()
            assertTrue(detail.contains("握手"))
            assertTrue(detail.contains("-1"))
        } finally {
            fixture.connection.close()
        }
    }

    @Test
    fun serverDisconnectionFailsPendingRequestWithoutWaitingForTimeout() = runTest {
        val fixture = ConnectionFixture(coroutineContext)
        try {
            fixture.connection.connectTestRuntime()
            val pendingRequest = async {
                runSuspendCatching { fixture.connection.request("turn/start", timeoutMillis = 600_000) }
            }
            runCurrent()

            fixture.socket.disconnect()
            runCurrent()

            assertTrue(pendingRequest.isCompleted)
            val error = pendingRequest.await().exceptionOrNull()
            assertTrue(error is ConnectionException)
            assertEquals("连接已关闭：server closed", error?.message)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(ConnectionStatus.Disconnected, fixture.connection.status.value)
            val warning = fixture.warnings.single()
            assertTrue(warning.contains("reason=websocket_closed"))
            assertTrue(warning.contains("close_code=1000"))
            assertFalse(warning.contains("server closed"))
            assertEquals(listOf(600_000L, DEFAULT_REQUEST_TIMEOUT_MILLIS), fixture.socket.responseTimeouts)
        } finally {
            fixture.connection.close()
        }
    }
}

private class ConnectionFixture(
    parentContext: CoroutineContext,
    autoOpen: Boolean = true,
    autoInitialize: Boolean = true,
    logWarning: ((String) -> Unit)? = null,
) {
    lateinit var socket: TestAppServerWebSocket
    val warnings = mutableListOf<String>()

    val connection = AppServerConnection(
        webSocketFactory = AppServerWebSocketFactory { listener ->
            TestAppServerWebSocket(listener, autoOpen, autoInitialize).also { socket = it }
        },
        json = Json,
        connectTimeoutMillis = 1_000,
        parentContext = parentContext,
        logWarning = { message ->
            warnings += message
            logWarning?.invoke(message)
        },
    )
}

private class TestAppServerWebSocket(
    private val listener: AppServerWebSocketListener,
    private val autoOpen: Boolean,
    private val autoInitialize: Boolean,
) : AppServerWebSocket {
    val requests = mutableListOf<JsonObject>()
    val responseTimeouts = mutableListOf<Long>()
    var cancelled = false
        private set

    override fun start() {
        if (autoOpen) listener.onOpen(this)
    }

    override fun setResponseTimeout(timeoutMillis: Long) {
        responseTimeouts += timeoutMillis
    }

    override fun send(text: String): Boolean {
        val request = Json.parseToJsonElement(text).jsonObject
        when (request.requiredString("method")) {
            "initialize" -> if (autoInitialize) respond(request, buildJsonObject {
                put("protocol", "agent-v1")
                put("engineId", "test")
            })
            "initialized" -> Unit
            else -> requests += request
        }
        return true
    }

    fun respond(request: JsonObject, result: JsonElement) {
        listener.onMessage(this, buildJsonObject {
            put("id", requireNotNull(request["id"]))
            put("result", result)
        }.toString())
    }

    fun disconnect() = listener.onClosed(this, 1000, "server closed")

    fun fail(error: Throwable, statusCode: Int? = null) = listener.onFailure(this, error, statusCode)

    fun receive(text: String) = listener.onMessage(this, text)

    fun notifyEvent() = receive("""{"method":"thread/status/changed","params":{}}""")

    override fun close(code: Int, reason: String): Boolean {
        listener.onClosed(this, code, reason)
        return true
    }

    override fun cancel() {
        cancelled = true
    }
}

private val inputCapabilities = com.tapmyagent.android.domain.EngineCapabilities(
    setOf("runtime.full", "input.apps", "input.plugins", "input.skills"),
)
