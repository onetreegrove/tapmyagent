package com.hebo.codex.domain
import kotlinx.coroutines.flow.MutableStateFlow
class CodexRepository {
    val activeServerId = MutableStateFlow("server")
    val created=mutableListOf<String>()
    val sent=mutableListOf<String>()
    suspend fun startConversation(server:String,cwd:String,options:ThreadOptions):String {created+=cwd; return "thread@"+cwd}
    suspend fun sendMessage(server:String,id:String,input:List<UserInputPart>,options:TurnOptions) {sent+=id; if(sent.size==1) throw java.io.IOException("connection lost")}
    suspend fun runShellCommand(server:String,id:String,command:String) {error("unexpected")}
    suspend fun readRemoteFilePreview(server:String,path:String):ByteArray = error("unexpected")
}
class FakeResult(val entries:List<FeatureEntry>,val failure:Throwable?)
suspend fun loadInputResources(repository:CodexRepository,serverId:String,cwd:String?,forceRefresh:Boolean):FakeResult=error("unexpected")
