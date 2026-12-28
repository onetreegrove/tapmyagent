package review
import com.hebo.codex.domain.*
import com.hebo.codex.data.remote.ProtocolMapper
import com.hebo.codex.ui.screens.home.NewTaskViewModel
import kotlinx.serialization.json.*
import java.lang.reflect.Proxy
fun main() {
    val repo=CodexRepository()
    val dr=Proxy.newProxyInstance(DraftRepository::class.java.classLoader,arrayOf(DraftRepository::class.java)){_,_,_-> error("draft calls unexpected")} as DraftRepository
    val vm=NewTaskViewModel(repo,dr,"server","/projectA")
    vm.sendQuickPhrase("quick phrase")
    check(vm.state.value.errorMessage!=null)
    vm.updateCwd("/projectB")
    vm.updateMessage("normal message")
    vm.startConversation()
    println("selected="+vm.state.value.cwd+" created="+repo.created+" sent="+repo.sent)
    check(repo.sent == listOf("thread@/projectA","thread@/projectB"))
    for (scenario in listOf("retry","model","draftSaveFailure")) {
        val r = CodexRepository()
        val screen = NewTaskViewModel(r,dr,"server","/projectA")
        if (scenario == "draftSaveFailure") {
            screen.updateMessage("normal")
            screen.startConversation()
            check(screen.state.value.errorMessage != null)
            check(screen.state.value.message == "normal")
            screen.updateCwd("/projectB")
            screen.startConversation()
            check(r.sent.last() == "thread@/projectB")
        } else {
            screen.sendQuickPhrase("same")
            if (scenario == "model") screen.updateOptions(ThreadOptions(model="other"))
            screen.sendQuickPhrase("same")
            check(r.created.size == if (scenario == "model") 2 else 1)
        }
        println("scenario="+scenario+" created="+r.created+" sent="+r.sent)
    }
    val old=ConversationState("server","server","thread","title","/projectA",model="old",reasoningEffort="low")
    val refreshed=old.withRefreshedConversation(old.copy(model="new",reasoningEffort="high"))
    println("refresh received new/high, actual="+refreshed.model+"/"+refreshed.reasoningEffort)
    val active=old.reduceConversationEvent(ConversationEvent.TurnStarted("turn")).copy(
        plan=ActiveTurnPlan("turn","test",emptyList()),activeItemKeys=setOf(ConversationItemKey("turn","item")))
    val steered=active.reduceConversationEvent(ConversationEvent.TurnStarted("turn"))
    println("same turn ack: plan="+steered.plan+" active keys="+steered.activeItemKeys)
    val finished=active.reduceConversationEvent(ConversationEvent.TurnCompleted("turn",ConversationTurnStatus.COMPLETED,null))
    val late=finished.reduceConversationEvent(ConversationEvent.TurnStarted("turn"))
    println("late ack: running="+late.isRunning+" turn="+late.history.turns.single().status)
    val page=Json.parseToJsonElement("""{"data":[{"turnId":"turn","item":{"type":"dynamicToolCall","id":"tool1","tool":"sample","arguments":{},"status":"completed","contentItems":[{"type":"inputAudio","audioUrl":"data:audio/wav;base64,AA=="}]}}],"nextCursor":null}""").jsonObject
    println("audio page="+runCatching { ProtocolMapper.threadItemPage(page,"turn") }.exceptionOrNull())
}
