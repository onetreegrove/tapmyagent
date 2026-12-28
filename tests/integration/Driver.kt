package com.tapmyagent.android.ui.agy
import com.tapmyagent.android.data.remote.*
import com.tapmyagent.android.domain.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

fun main(args: Array<String>)=runBlocking {
    val uri="wss://127.0.0.1:"+args[0]
    val code=readln()
    fun client(path:String,key:String)=AppServerConnection(JavaWebSocketAppServerWebSocketFactory(uri+path,key),Json,10000,coroutineContext)
    suspend fun reject(path:String,key:String) {
        val c=client(path,key)
        try { check(runCatching{c.connect()}.isFailure) } finally { c.abort() }
    }
    reject("/agy",code)
    val pair=client("/pair",code)
    val token=try {
        pair.connect()
        check(pair.isPairing)
        pair.request("mac/pair").jsonObject.requiredString("token")
    } finally {pair.abort()}
    reject("/pair",code)
    println("One-time pairing OK")
    val viewer=readln()
    if (args.getOrNull(1)=="synthetic") {
        val store=object: ReceiptStore {
            val tickets=mutableMapOf<String,PendingDelivery>()
            override fun read(key:String)=tickets[key]
            override fun write(key:String,value:PendingDelivery?) {
                if(value==null)tickets.remove(key) else tickets[key]=value
            }
        }
        suspend fun session(key:String, block:suspend (AppServerConnection)->Unit){
            val conn=client("/agy",key)
            try{
                conn.connect()
                conn.verifyEngine(Engine.AGY)
                block(conn)
            }finally{ conn.abort() }
        }
        session(viewer){ reader ->
            check(AppServerApi(reader).resumeThread("one").optionalString("agyRevision")==null)
            check(runCatching{reader.request("agy/continue",buildJsonObject {})}.isFailure)
        }
        var original=""
        session(token){ writer ->
            val api=AppServerApi(writer)
            check(api.resumeThread("special").optionalString("agyRevision")==null)
            val snapshot=api.resumeThread("one")
            check(ProtocolMapper.resumedThreadSnapshot(snapshot).summary.canAcceptDirectInput==true)
            original=snapshot.requiredString("agyRevision")
            val lost=runCatching{
                AgyDelivery(store).submit("s","one",original,"测试文本\n第二行",false){ method,params ->
                    check(writer.agyRequest(method,params)=="sending")
                    throw java.io.IOException("simulate lost gateway receipt")
                }
            }
            check(lost.isFailure && store.tickets.size==1)
        }
        session(token){ writer ->
            val delivery=AgyDelivery(store)
            delivery.submit("s","one",null,"测试文本\n第二行",true){ method,params ->
                check(method=="agy/receipt")
                writer.agyRequest(method,params)
            }
            check(store.tickets.isEmpty())
            check(runCatching{delivery.submit("s","one",original,"stale",false,request = writer::agyRequest)}.isFailure)
            val api=AppServerApi(writer)
            delivery.submit("s","two",api.resumeThread("two").requiredString("agyRevision"),"同名项目",false,request = writer::agyRequest)
            delay(1600)
            for(id in listOf("one","two")){
                val snap=ProtocolMapper.resumedThreadSnapshot(api.resumeThread(id))
                check(snap.turns.size==2)
                val items=ProtocolMapper.threadItemPage(api.listThreadItems(id,"turn-2"),"turn-2").data
                check(items.size==2 && items.last() is ConversationItem.AgentMessage)
            }
        }
        println("AGY JVM write integration OK: viewer denied, lost receipt, reconnect, stale draft, two projects")
        return@runBlocking
    }
    reject("/codex",viewer)
    val view=client("/agy",viewer)
    try {
        view.connect()
        view.verifyEngine(Engine.AGY)
        println("REVOKE-VIEWER")
        check(readln()=="revoked")
        delay(2200)
        check(view.status.value !is ConnectionStatus.Connected)
    } finally {view.abort()}
    reject("/agy",viewer)
    println("Viewer isolation and forced logout OK")
    val c=client("/agy",token)
    try {
        c.connect()
        c.verifyEngine(Engine.AGY)
        val projects=c.request("agy/projects").jsonObject
        val threads=projects.requiredArray("threads").map{ProtocolMapper.threadSummary(it.jsonObject)}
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
            val reader=client("/agy",token)
            try {
                reader.connect()
                reader.verifyEngine(Engine.AGY)
                val api=AppServerApi(reader)
                val threads=reader.request("agy/projects").jsonObject.requiredArray("threads")
                    .map { ProtocolMapper.threadSummary(it.jsonObject) }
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
    val codex=client("/codex",token)
    try {
        codex.connect()
        codex.verifyEngine(Engine.CODEX)
        val data=AppServerApi(codex).listThreads(limit=2).requiredArray("data")
        data.forEach {ProtocolMapper.threadSummary(it.jsonObject)}
        println("Codex 8391 existing shared connection OK, page size "+data.size)
    } finally {codex.abort()}
}
