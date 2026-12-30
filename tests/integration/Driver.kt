package com.tapmyagent.android.integration
import com.tapmyagent.android.data.remote.*
import com.tapmyagent.android.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

fun main(args: Array<String>)=runBlocking {
    val uri="wss://127.0.0.1:"+args[0]
    val code=readln()
    fun client(path:String,key:String)=AppServerConnection(JavaWebSocketAppServerWebSocketFactory(uri+path,key),Json,10000,coroutineContext)
    suspend fun reject(path:String,key:String) {
        val c=client(path,key)
        try { check(runCatching{c.connect()}.isFailure) } finally { c.abort() }
    }
    reject("/engines/agy",code)
    val pair=client("/pair",code)
    val token=try {
        pair.connect()
        pair.verifyGateway("pair")
        pair.request("device/pair").jsonObject.requiredString("token")
    } finally {pair.abort()}
    reject("/pair",code)
    println("One-time pairing OK")
    val viewer=readln()
    suspend fun directory(key:String, watch:Boolean=false):Pair<AppServerConnection,List<Engine>> {
        val control=client("/gateway",key)
        try {
            control.connect()
            control.verifyGateway("gateway")
            val result=control.request("engines/list",buildJsonObject { put("subscribe",watch) }).jsonObject
            return control to result.engineList()
        } finally { if(!watch)control.abort() }
    }
    suspend fun checkViews(connection: AppServerConnection, name: String): List<ThreadSummary> {
        val window = ActivityWindow.local()
        val first = connection.activityPage(refresh = true, window = window)
        val all = first.data.toMutableList()
        var cursor = first.nextCursor
        while (cursor != null) {
            val page = connection.activityPage(cursor = cursor, window = window, snapshotId = first.snapshotId)
            all += page.data
            cursor = page.nextCursor
        }
        check(all.isNotEmpty() && all.map { it.id }.distinct().size == all.size)
        check(all.zipWithNext().all { (a,b) -> a.effectiveRecency() >= b.effectiveRecency() })
        check(first.projects.sumOf { it.count } == all.size)
        val projects = first.projects.associateBy { it.key }
        check(all.all { projects[it.projectKey]?.name == it.projectName })
        val largest = first.projects.maxBy { it.count }
        check(first.projects.zipWithNext().all { (a,b) -> a.lastActiveAt >= b.lastActiveAt })
        check(first.times.sumOf { it.count } == all.size)
        val timeKeys = listOf("t:today","t:yesterday","t:week","t:month","t:older")
        check(all.all { thread ->
            val at = thread.effectiveRecency()
            val i = window.dayStarts.indexOfFirst { at > 0 && at >= it }
            thread.timeKey == timeKeys[if (i < 0) 4 else i]
        })
        for (group in first.projects + first.times) {
            val rows = mutableListOf<ThreadSummary>()
            do {
                val page = connection.activityPage(groupKey = group.key, cursor = cursor, window = window, snapshotId = first.snapshotId)
                rows += page.data
                cursor = page.nextCursor
            } while (cursor != null)
            check(rows.size == group.count)
            check(rows == all.filter { it.projectKey == group.key || it.timeKey == group.key })
        }
        val scoped = connection.request("activity/search",buildJsonObject {
            put("query", "")
            put("project", largest.key)
            putJsonArray("ids") { add(all.first { it.projectKey == largest.key }.id) }
        }).jsonObject
        check(scoped.requiredArray("data").size == 1 && scoped.requiredLong("total") == 1L)
        if (name != "Third adapter") {
            // Derive a transient search term from public history. No message text is logged.
            var found = false
            for (sample in all.filter { it.status != ThreadRuntimeStatus.ACTIVE }.take(6)) {
                val turns = AppServerApi(connection).listThreadTurns(sample.id, limit = 4).requiredArray("data")
                val candidate = turns.flatMap { it.jsonObject.requiredArray("items") }.map { it.jsonObject }
                    .firstOrNull { it["type"]?.jsonPrimitive?.content == "agentMessage" &&
                        it.optionalString("phase") != "commentary" && !it.optionalString("text").isNullOrBlank() } ?: continue
                val query = candidate.requiredString("text").trim().take(24).trimEnd { it.isHighSurrogate() }
                val result = connection.request("activity/search",buildJsonObject {
                    put("text",true)
                    put("query",query)
                    putJsonArray("ids") { add(sample.id) }
                }).jsonObject
                val hit = result.requiredArray("data").single().jsonObject
                check(hit.requiredString("id") == sample.id && hit.requiredString("snippet").contains(query, true))
                check(turns.any { t -> t.jsonObject.requiredString("id") == hit.requiredString("turnId") &&
                    t.jsonObject.requiredArray("items").any { it.jsonObject.requiredString("id") == hit.requiredString("itemId") } })
                found = true
                break
            }
            check(found)
            println("$name scoped message search and exact turn/item OK")
        }
        val last = all.last()
        val focused = connection.activityPage(focusId = last.id, window = window, draftIds = setOf(last.id, "missing-test-thread"))
        check(focused.focus == last && focused.missingDraftIds == setOf("missing-test-thread"))
        check(connection.activityPage(searchTerm = largest.name).projects.any { it.key == largest.key })
        val replacement = connection.activityPage(refresh = true, window = window)
        check(replacement.snapshotId != first.snapshotId)
        val expired = runCatching {
            connection.activityPage(groupKey = largest.key, window = window, snapshotId = first.snapshotId)
        }.exceptionOrNull()
        check(expired is ActivitySnapshotChanged)
        check(connection.activityPage(window = window, snapshotId = replacement.snapshotId).data == replacement.data)
        println("$name activity OK: ${all.size} threads, ${projects.size} projects, times=${first.times.map { it.name to it.count }}, ${largest.count} in largest project")
        return all
    }
    val viewerEngine=directory(viewer).second.single()
    check(viewerEngine.id=="agy" && viewerEngine.available && !viewerEngine.capabilities.submit)
    val catalog=directory(token).second
    val desktop=catalog.single { it.id=="agy" }
    check(desktop.available && desktop.capabilities.nativeProjects)
    reject("/engines/unknown",token)
    reject("/agy",token)
    suspend fun revokeViewer() {
        reject("/engines/codex",viewer)
        val view=client("/engines/agy",viewer)
        try {
            view.connect()
            view.verifyEngine(viewerEngine)
            println("REVOKE-VIEWER")
            check(readln()=="revoked")
            withTimeout(6000) { view.status.first { it !is ConnectionStatus.Connected } }
            check(view.status.value !is ConnectionStatus.Connected)
        } finally {view.abort()}
        reject("/engines/agy",viewer)
        println("Viewer isolation and forced logout OK")
    }
    if (args.getOrNull(1)=="synthetic") {
        val approvalPeer=AppServerConnection(
            JavaWebSocketAppServerWebSocketFactory("wss://127.0.0.1:"+args[2],"synthetic"),
            Json,10000,coroutineContext)
        try {
            approvalPeer.connect()
            approvalPeer.verifyEngine(Engine("codex","Synthetic","agent-v1","online",setOf("thread.list","runtime.full","activity.groups","activity.snapshots")))
            withTimeout(10000) {
                val pending=async(start=CoroutineStart.UNDISPATCHED) {
                    approvalPeer.events.first { it is ServerEvent.Request } as ServerEvent.Request
                }
                approvalPeer.request("thread/resume")
                val request=pending.await()
                check(request.method=="item/commandExecution/requestApproval")
                check(request.params.requiredString("threadId")=="approval-test")
                approvalPeer.respond(request.id,buildJsonObject { put("decision","decline") })
                check(approvalPeer.request("thread/list").jsonObject["count"]==JsonPrimitive(1))
            }
            println("Synthetic approval round trip OK")
        } finally { approvalPeer.abort() }
        check(desktop.capabilities.submit && desktop.capabilities.desktopModels)
        check(desktop.capabilities.desktopDetails && !viewerEngine.capabilities.desktopFiles)
        val (control, initial)=directory(token,true)
        try {
            val third=initial.single { it.id!=desktop.id }
            check(third.available && !third.capabilities.runtimeTools && !third.capabilities.nativeProjects)
            reject("/engines/"+third.id,viewer)
            val other=client("/engines/"+third.id,token)
            try {
                other.connect()
                check(runCatching { other.verifyEngine(desktop) }.isFailure)
                other.verifyEngine(third)
                checkViews(other,"Third adapter")
                val api=AppServerApi(other)
                check(api.listThreads().requiredArray("data").size==3)
                check(ProtocolMapper.resumedThreadSnapshot(api.resumeThread("one")).turns.isNotEmpty())
                check(runCatching { other.request("turn/start") }.isFailure)
            } finally {other.abort()}
            val changed=withTimeout(15000){control.events.first { it is ServerEvent.Notification && it.method=="engines/changed" }}
            val next=(changed as ServerEvent.Notification).params.engineList()
            check(!next.single { it.id==third.id }.available && next.single { it.id==desktop.id }.available)
            println("Third engine discovery, history, isolation and live catalog change OK")
        } finally {control.abort()}

        val store=object: ReceiptStore {
            val tickets=mutableMapOf<String,PendingDelivery>()
            override fun read(key:String)=tickets[key]
            override fun write(key:String,value:PendingDelivery?) {
                if(value==null)tickets.remove(key) else tickets[key]=value
            }
        }
        suspend fun session(key:String, block:suspend (AppServerConnection)->Unit){
            val conn=client("/engines/agy",key)
            try{
                conn.connect()
                conn.verifyEngine(if(key==viewer)viewerEngine else desktop)
                block(conn)
            }finally{ conn.abort() }
        }
        session(viewer){ reader ->
            checkViews(reader,"AGY viewer")
            check(AppServerApi(reader).resumeThread("one").optionalString("inputRevision")==null)
            check(runCatching{reader.request("message/submit",buildJsonObject {})}.isFailure)
        }
        lateinit var submitted: JsonObject
        var original=""
        session(token){ writer ->
            val api=AppServerApi(writer)
            check(api.resumeThread("special").optionalString("inputRevision")==null)
            val snapshot=api.resumeThread("one")
            check(ProtocolMapper.resumedThreadSnapshot(snapshot).summary.canAcceptDirectInput==true)
            check(snapshot.requiredBoolean("desktopQueue"))
            check(!api.resumeThread("special").requiredBoolean("desktopQueue"))
            original=snapshot.requiredString("inputRevision")
            val lost=runCatching{
                ReceiptDelivery(store).submit("s","one",original,"测试文本\n第二行",false){ method,params ->
                    submitted=params
                    check(writer.receiptRequest(method,params)=="sending")
                    throw java.io.IOException("simulate lost gateway receipt")
                }
            }
            check(lost.isFailure && store.tickets.size==1)
        }
        session(token){ writer ->
            val delivery=ReceiptDelivery(store)
            delivery.submit("s","one",null,"测试文本\n第二行",true){ method,params ->
                check(method=="message/receipt")
                writer.receiptRequest(method,params)
            }
            check(store.tickets.isEmpty())
            check(writer.receiptRequest("message/submit",submitted)=="confirmed")
            val changed=JsonObject(submitted + ("model" to JsonPrimitive("pro")))
            check(runCatching { writer.receiptRequest("message/submit",changed) }.exceptionOrNull() is RpcException)
            check(writer.receiptRequest("message/receipt",submitted)=="confirmed")
            check(runCatching{delivery.submit("s","one",original,"stale",false,request = writer::receiptRequest)}.isFailure)
            val api=AppServerApi(writer)
            val rev = api.resumeThread("two").requiredString("inputRevision")
            val current = kotlinx.coroutines.flow.MutableStateFlow(ConversationState("s","test","two","two","test",
                inputRevision = rev, desktopQueue = true))
            var saved: String? = null
            val outbox = DesktopOutbox(this@runBlocking, { saved }, { saved = it; true }, { current }, {}) { msg, send ->
                writer.desktopRequest("two", msg, send)
            }
            try {
                outbox.enqueue(DesktopMessage("同名项目", "pro", rev))
                withTimeout(12000) { outbox.messages.first { it.firstOrNull()?.delivered == true } }
                val updated = api.resumeThread("two").requiredString("inputRevision")
                check(updated != rev)
                current.value = current.value.copy(inputRevision = updated)
                withTimeout(5000) { outbox.messages.first { it.isEmpty() } }
                check(saved == "[]")
            } finally { outbox.stop() }
            for(id in listOf("one","two")){
                val snap=ProtocolMapper.resumedThreadSnapshot(api.resumeThread(id))
                check(snap.turns.size==2)
                val items=ProtocolMapper.threadItemPage(api.listThreadItems(id,"turn-2"),"turn-2").data
                check(items.size==2 && items.last() is ConversationItem.AgentMessage)
            }
        }
        session(token){ writer ->
            val api=AppServerApi(writer)
            check(desktop.capabilities.desktopControl && !viewerEngine.capabilities.desktopControl)
            for(action in listOf("steer","stop")){
                val key=checkNotNull(api.resumeThread("one").desktopLive()?.key)
                val params=buildJsonObject {
                    put("threadId","one")
                    put("key",key)
                    put("action",action)
                    if(action=="steer")put("text","本轮补充")
                }
                check(writer.request("desktop/control",params).jsonObject.requiredString("status")=="offered")
                check(runCatching{writer.request("desktop/control",params)}.isFailure)
            }
        }
        revokeViewer()
        println("AGY JVM Hook integration OK: steer, stop, replay denied")
        println("AGY JVM write integration OK: viewer denied, lost receipt, reconnect, stale draft, two projects")
        return@runBlocking
    }
    revokeViewer()
    val c=client("/engines/agy",token)
    try {
        c.connect()
        c.verifyEngine(desktop)
        val threads=checkViews(c,"AGY")
        val api=AppServerApi(c)
        val page=api.listThreads().requiredArray("data").map{ProtocolMapper.threadSummary(it.jsonObject)}
        check(threads.size>=page.size && page.isNotEmpty() && threads.all{it.canAcceptDirectInput==false})
        val sample=threads.first{it.title.startsWith("Android desktop check ")}
        val snap=ProtocolMapper.resumedThreadSnapshot(api.resumeThread(sample.id))
        check(snap.turns.size>=4)
        val items=snap.turns.flatMap{ProtocolMapper.threadItemPage(api.listThreadItems(sample.id,it.id),it.id).data}
        check(items.any{it is ConversationItem.AgentMessage && it.text.contains("R59 R60")})
        check(items.any{it is ConversationItem.UserMessage})
        check(runCatching{c.request("agy/configure")}.isFailure)
        check(runCatching{c.request("thread/start")}.isFailure)
        println("Desktop read-only OK, "+threads.size+" sessions, "+snap.turns.size+" test turns, "+items.size+" rendered items")
    } finally { c.abort() }
    // Optional readback of the two explicitly selected desktop probes. Never submit a turn.
    System.getenv("P0_THREAD_IDS")?.let { value ->
        val ids=value.split(",")
        check(ids.size==2 && ids.distinct().size==2 && ids.all { it.isNotBlank() })
        suspend fun readProbes(): List<List<String>> {
            val reader=client("/engines/agy",token)
            try {
                reader.connect()
                reader.verifyEngine(desktop)
                val api=AppServerApi(reader)
                val threads=checkViews(reader,"AGY probes")
                val selected=ids.map { id -> threads.single { it.id==id } }
                check(selected.map { it.cwd }.distinct().size==2)
                return selected.map { thread ->
                    check(thread.canAcceptDirectInput==false)
                    val snapshot=ProtocolMapper.resumedThreadSnapshot(api.resumeThread(thread.id))
                    val turns=snapshot.turns.sortedBy { it.id.removePrefix("turn-").toInt() }
                    check(turns.size>=2 && turns.distinctBy { it.id }.size==turns.size)
                    val (previous,current)=turns.takeLast(2).map { turn ->
                        ProtocolMapper.threadItemPage(api.listThreadItems(thread.id,turn.id),turn.id).data
                    }
                    fun question(items:List<ConversationItem>)=items.filterIsInstance<ConversationItem.UserMessage>()
                        .single().content.filterIsInstance<UserMessagePart.Text>().single().text.trim()
                    val prefix=question(previous).take(5)
                    val prompt=question(current)
                    val marker=Regex("P0-[a-f0-9]{12}").findAll(prompt).single().value
                    check(prefix.length==5 && prefix !in prompt && current.size==2)
                    val reply=current.filterIsInstance<ConversationItem.AgentMessage>().single().text.trim()
                    check(reply.lines().filter { it.isNotBlank() }.map { it.trim() }==listOf(marker,prefix))
                    listOf(thread.cwd,marker)+turns.map { it.id }+current.map { it.id }
                }.also { check(it[0][1]!=it[1][1]) }
            } finally { reader.abort() }
        }
        val first=readProbes()
        delay(1600)
        check(first==readProbes())
        println("P0 two projects OK: original threads, context and unique turns after reconnect")
    }
    val codex=client("/engines/codex",token)
    try {
        codex.connect()
        codex.verifyEngine(catalog.single { it.id=="codex" })
        val threads = checkViews(codex,"Codex")
        val api = AppServerApi(codex)
        val features = StableFeatureApi(api)
        // app/installed resolves IDs in the live runtime, not the entire history index.
        // This read-only test must not resume a cold conversation behind the user's back.
        val loaded = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = api.loadedThreads(cursor)
            page.requiredArray("data").forEach { loaded.add(it.jsonPrimitive.content) }
            cursor = page.optionalString("nextCursor")
            check(cursor == null || cursors.add(cursor))
        } while (cursor != null)
        println("Codex loaded threads=" + loaded.size)
        val sample = threads.firstOrNull { it.id in loaded }
        threads.firstOrNull { it.id !in loaded }?.let { cold ->
            val rejected = runCatching { features.installedApps(cold.id) }.exceptionOrNull()
            check(rejected is RpcException && rejected.code == -32600 && rejected.message.contains("not found", true)) {
                "Unexpected response for an unloaded conversation"
            }
            println("Codex unloaded app/installed rejected as expected")
        }
        suspend fun verifyMentions(cwd: String, thread: String?) {
            val mentions = features.inputResources('@', cwd, thread, catalog.single { it.id == "codex" }.capabilities)
            // The UI aggregates source failures. Probe only the failed read, without
            // printing the conversation ID, RPC payload, credentials or error text.
            if (FeatureArea.APPS in mentions.failed) {
                val started = System.nanoTime()
                val failure = runCatching { features.installedApps(thread) }.exceptionOrNull()
                val outcome = when (failure) {
                    null -> "retry succeeded"
                    is RpcException -> {
                        val categories = listOf("not loaded", "not found", "not initialized", "not subscribed",
                            "unsupported", "invalid", "not active", "not running", "resume", "unknown thread")
                        val category = categories.firstOrNull { failure.message.contains(it, ignoreCase = true) }
                        "RPC code=" + failure.code + " category=" + (category ?: "other")
                    }
                    else -> failure.javaClass.simpleName
                }
                println("installedApps scoped=" + (thread != null) + " retry=" + outcome +
                    " elapsedMs=" + (System.nanoTime() - started) / 1_000_000)
            }
            check(mentions.failed.isEmpty()) { "Mention sources failed: " + mentions.failed }
            check(mentions.entries.all { it.kind == FeatureKind.APP || it.kind == FeatureKind.PLUGIN })
            check(codex.status.value is ConnectionStatus.Connected)
            println("Codex installed mentions OK, count=" + mentions.entries.size)
        }
        verifyMentions(threads.first().cwd, null)
        if (sample != null) {
            verifyMentions(sample.cwd, sample.id)
        } else {
            val cwd = java.nio.file.Files.createTempDirectory("tapmyagent-scope-")
            try {
                val ephemeral = api.startThread(cwd.toString(), ThreadOptions(
                    ephemeral = true, sandboxMode = SandboxMode.READ_ONLY, approvalPolicy = ApprovalPolicy.NEVER
                )).getValue("thread").jsonObject.requiredString("id")
                try {
                    verifyMentions(cwd.toString(), ephemeral)
                } finally {
                    codex.request("thread/unsubscribe",buildJsonObject { put("threadId",ephemeral) })
                }
            } finally { java.nio.file.Files.deleteIfExists(cwd) }
        }
        val data=AppServerApi(codex).listThreads(limit=2).requiredArray("data")
        data.forEach {ProtocolMapper.threadSummary(it.jsonObject)}
        println("Codex 8391 existing shared connection OK, page size "+data.size)
    } finally {codex.abort()}
}
