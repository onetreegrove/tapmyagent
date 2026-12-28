package com.hebo.codex.data.remote
import com.hebo.codex.domain.UserInputPart
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
fun main(args:Array<String>)=runBlocking {
    val tid=args[1]
    val factory=JavaWebSocketAppServerWebSocketFactory("ws://127.0.0.1:"+args[0],readln())
    val conn=AppServerConnection(factory,Json,4500L,coroutineContext)
    try {
        conn.connect()
        val api=AppServerApi(conn)
        val finished=CompletableDeferred<Unit>()
        val job=launch(start=CoroutineStart.UNDISPATCHED){
            conn.events.collect { e ->
                when(e) {
                    is ServerEvent.Notification -> {
                        if(e.method=="item/agentMessage/delta"||e.method=="turn/completed"||e.method=="serverRequest/resolved"){
                            val parsed=ProtocolMapper.notification("probe",e.method,e.params)
                            println("Android event ${e.method} ${parsed.conversationEvent?.javaClass?.simpleName}")
                            if(e.method=="serverRequest/resolved") finished.complete(Unit)
                        }
                    }
                    is ServerEvent.Request -> if(e.method=="item/commandExecution/requestApproval"){
                        val parsed=ProtocolMapper.pendingServerRequest(e.method,e.params,"probe:${e.id}",System.currentTimeMillis())
                        println("Android approval "+parsed.javaClass.simpleName)
                        delay(450)
                        conn.respond(e.id,buildJsonObject {put("decision","decline")})
                    }
                }
            }
        }
        val snapshot=ProtocolMapper.resumedThreadSnapshot(api.resumeThread(tid))
        check(snapshot.summary.id==tid)
        println("Android resumed "+snapshot.turns.map{it.status})
        val page=ProtocolMapper.threadItemPage(api.listThreadItems(tid,args[2]),args[2])
        println("Android parsed items "+page.data.size)
        val ack=api.steerTurn(tid,args[2],UUID.randomUUID().toString(),listOf(UserInputPart.Text("PHONE_EXTRA")))
        check(ack["turnId"]?.jsonPrimitive?.content==args[2])
        println("Android steer acknowledged")
        withTimeout(17000){finished.await()}
        job.cancelAndJoin()
    } finally {conn.close()}
}
