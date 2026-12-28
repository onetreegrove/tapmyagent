package com.hebo.codex.ui.agy
import com.hebo.codex.data.remote.*
import com.hebo.codex.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

fun main(args: Array<String>)=runBlocking {
    val uri="wss://127.0.0.1:"+args[0]
    val token=readln()
    fun client(key:String=token)=AppServerConnection(JavaWebSocketAppServerWebSocketFactory(uri,key),Json,5000,coroutineContext)
    val bad=client("bad")
    check(runCatching{bad.connect()}.isFailure)
    bad.abort()
    var c=client()
    try {
        c.connect()
        c.verifyEngine(Engine.AGY)
        check(runCatching{c.verifyEngine(Engine.CODEX)}.isFailure)
        var api=AppServerApi(c)
        val projects=c.request("agy/projects").jsonObject.requiredArray("directories").map{it.jsonPrimitive.content}
        check(projects.size==2)
        val first=ProtocolMapper.threadMetadata(api.startThread(projects.first())).summary
        val second=ProtocolMapper.threadMetadata(api.startThread(projects.last())).summary
        check(first.id!=second.id && first.cwd!=second.cwd)
        val rows=api.listThreads().requiredArray("data").map{ProtocolMapper.threadSummary(it.jsonObject)}
        check(groupRecentProjects(rows).size==2)
        fun params(id:String) = buildJsonObject {put("threadId",id)}
        val opt=Json.decodeFromString<AgySettings>(c.request("agy/configure",buildJsonObject {
            put("threadId",first.id);put("key","mode");put("value","plan");put("remember",true);put("setDefault",true)
        }).toString())
        check(opt.mode=="规划模式")
        check(c.request("agy/projects").jsonObject["defaultMode"]?.jsonPrimitive?.content=="plan")
        check(Json.decodeFromString<AgySettings>(c.request("agy/options",params(second.id)).toString()).remembered.isBlank())
        check(ProtocolMapper.resumedThreadSnapshot(api.resumeThread(first.id)).summary.id==first.id)
        println("WSS auth, engine, two projects, create, resume and isolated modes OK")
        if(args[1]=="real")return@runBlocking
        check(ProtocolMapper.resumedThreadSnapshot(api.resumeThread("inside")).turns.single().items.size==2)
        val forkId=ProtocolMapper.threadMetadata(api.forkThread("inside")).summary.id
        check(forkId!="inside" && ProtocolMapper.resumedThreadSnapshot(api.resumeThread(forkId)).turns.single().items.size==2)
        val tasks=listOf(first,second).map { s ->
            api.startTurn(s.id,"client-"+s.id,listOf(UserInputPart.Text("test"))).requiredObject("turn").requiredString("id")
        }
        delay(350)
        val live=api.listThreads(includedThreadIds=listOf(first.id,second.id)).requiredArray("data").map{ProtocolMapper.threadSummary(it.jsonObject)}
        check(live.size==2 && live.all{it.taskGroup(null)==TaskGroup.APPROVAL})
        api.steerTurn(first.id,tasks.first(),"s",listOf(UserInputPart.Text("steer")))
        c.close()
        c=client()
        c.connect()
        api=AppServerApi(c)
        val events=mutableListOf<ServerEvent.Request>()
        val job=launch(start=CoroutineStart.UNDISPATCHED){
            c.events.collect{ e ->
                if(e is ServerEvent.Notification)ProtocolMapper.notification("a",e.method,e.params)
                if(e is ServerEvent.Request){
                    ProtocolMapper.pendingServerRequest(e.method,e.params,"key",0)
                    events+=e
                }
            }
        }
        for(s in listOf(first,second)){
            val snap=ProtocolMapper.resumedThreadSnapshot(api.resumeThread(s.id))
            val items=snap.turns.single().items
            check(items.any{it is ConversationItem.AgentMessage && it.text=="hello world"})
            check(items.any{it is ConversationItem.FileChange})
        }
        withTimeout(4000){while(events.size<2)delay(10)}
        val req=events.single{it.params.requiredString("threadId")==first.id}
        c.respond(req.id,buildJsonObject{put("decision","decline")})
        api.interruptTurn(second.id,tasks.last())
        delay(300)
        val done=ProtocolMapper.threadTurnPage(api.listThreadTurns(first.id)).data.single()
        val stopped=ProtocolMapper.threadTurnPage(api.listThreadTurns(second.id)).data.single()
        check(done.status==ConversationTurnStatus.COMPLETED && stopped.status==ConversationTurnStatus.INTERRUPTED)
        check(done.items.any{it is ConversationItem.AgentMessage && it.text=="chosen deny"})
        check(ProtocolMapper.threadItemPage(api.listThreadItems(first.id,done.id),done.id).data.isNotEmpty())
        job.cancelAndJoin()
        println("History, fork, tools, diff, steer, concurrent approvals, replay, reject, cancel OK")
    } finally {c.close()}
}
