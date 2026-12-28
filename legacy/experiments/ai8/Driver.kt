package com.hebo.codex.ui.agy
import com.hebo.codex.data.remote.*
import com.hebo.codex.domain.*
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
    val codex=client("/codex",token)
    try {
        codex.connect()
        codex.verifyEngine(Engine.CODEX)
        val data=AppServerApi(codex).listThreads(limit=2).requiredArray("data")
        data.forEach {ProtocolMapper.threadSummary(it.jsonObject)}
        println("Codex 8391 existing shared connection OK, page size "+data.size)
    } finally {codex.abort()}
}
