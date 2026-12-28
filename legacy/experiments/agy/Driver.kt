package com.hebo.codex.ui.agy

import com.hebo.codex.data.remote.*
import java.util.UUID
import java.util.concurrent.*

internal class Client(port: String,key:String) : AppServerWebSocketListener {
    val q = LinkedBlockingQueue<String>()
    val conn = JavaWebSocketAppServerWebSocketFactory("wss://127.0.0.1:"+port, key).create(this)
    init { conn.start() }
    override fun onOpen(webSocket:AppServerWebSocket) {}
    override fun onMessage(webSocket:AppServerWebSocket,text:String) {q.add(text)}
    override fun onBinaryMessage(webSocket:AppServerWebSocket) {q.add("binary")}
    override fun onClosed(webSocket:AppServerWebSocket,code:Int,reason:String) {q.add("closed "+code+" "+reason)}
    override fun onFailure(webSocket:AppServerWebSocket,error:Throwable,statusCode:Int?) {q.add("failed "+statusCode+" "+error)}
    fun read(until:(AgySnapshot)->Boolean):AgySnapshot {
        repeat(30){
            val raw=q.poll(5,TimeUnit.SECONDS)?:error("timeout")
            check(raw.startsWith("{")){raw}
            val s=decodeAgy(raw)
            check(s.error.isEmpty()){s.error}
            if(until(s))return s
        }
        error("missing state")
    }
}
fun main(args:Array<String>){
    val port=args[0]
    val key=readln()
    val denied=Client(port,"invalid")
    val rejection=denied.q.poll(5,TimeUnit.SECONDS)?:error("timeout")
    check(rejection.contains("401")){rejection}
    println(rejection)
    println("401 verified")
    var c=Client(port,key)
    try{
        var s=c.read { it.idle }
        if(args.getOrNull(1)=="real"){
            c.conn.send(s.command("new"))
            s=c.read{it.idle && it.session.isNotEmpty()}
            val id=s.session
            check(s.choices.map{it.id}.containsAll(listOf("model","mode","thought_level")))
            c.conn.send(s.command("choose","mode","plan"))
            s=c.read{it.idle && it.choices.first{it.id=="mode"}.current=="plan"}
            c.conn.send(s.command("new"))
            s=c.read{it.idle && it.session!=id}
            c.conn.send(s.command("refresh"))
            s=c.read{it.idle}
            c.conn.send(s.command("load",value=id))
            s=c.read{it.idle && it.session==id}
            println("AGY real CLI + Kotlin WSS verified (no prompt), options "+s.choices.size)
            return
        }
        check(s.sessions.single().id=="inside")
        c.conn.send(s.command("new"))
        s=c.read{it.idle && it.session=="active"}
        c.conn.send(s.command("choose","mode","plan"))
        s=c.read{it.idle && it.choices.single().current=="plan"}
        c.conn.send(s.command("send",value="test",receipt=UUID.randomUUID().toString()))
        s=c.read{it.permissions.isNotEmpty()}
        check(s.items.any{it.text=="hello world"})
        c.conn.cancel()
        c=Client(port,key)
        s=c.read{it.permissions.isNotEmpty()}
        check(s.running)
        c.conn.send(s.command("permission",s.permissions.single().key,"deny"))
        s=c.read{it.idle}
        check(s.items.last().text=="chosen deny")
        println("new, options, streamed chunks, reconnect, reject verified")
        c.conn.send(s.command("send",value="second",receipt=UUID.randomUUID().toString()))
        s=c.read{it.permissions.isNotEmpty()}
        c.conn.send(s.command("cancel"))
        s=c.read{it.idle}
        check(s.permissions.isEmpty())
        c.conn.send(s.command("load",value="inside"))
        s=c.read{it.idle && it.session=="inside"}
        check(s.items.single().text=="old")
        println("cancel and load verified")
    }finally{c.conn.cancel()}
}
