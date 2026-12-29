package com.tapmyagent.android.ui.screens.chat

import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.ConversationTurn
import com.tapmyagent.android.domain.ConversationTurnStatus
import com.tapmyagent.android.domain.DesktopMessage
import com.tapmyagent.android.domain.desktopLive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopDetailsTest {
    private val running = ConversationState("server", "name", "thread", "title", "/work", isRunning = true)
    private val delivered = DesktopMessage("previous", null, "r1", started = true, delivered = true)

    private fun event(fields: String) =
        Json.parseToJsonElement("""{"desktopLive":{$fields}}""").jsonObject.desktopLive()!!

    @Test fun stopReceiptHidesProgressWithoutRewritingTurnHistory() {
        val turn = ConversationTurn("active", ConversationTurnStatus.IN_PROGRESS)
        val stopped = running.copy(activeTurnId = turn.id, desktopLive = event(""""phase":"Stop","reason":"TERMINAL_CUSTOM_HOOK""""))
        assertEquals("处理过程", activityLabel(turn, stopped))
        assertEquals("处理中…", activityLabel(turn))
        assertEquals("处理失败", activityLabel(turn.copy(status = ConversationTurnStatus.FAILED), stopped))
        assertEquals("已停止", activityLabel(turn.copy(status = ConversationTurnStatus.INTERRUPTED), stopped))
    }

    @Test fun staleHistoryCannotRestartProgressAfterStopOrIdle() {
        val turn = ConversationTurn("old", ConversationTurnStatus.IN_PROGRESS)
        for (id in listOf(turn.id, null, "new")) {
            val stopped = running.copy(activeTurnId = id, desktopLive = event(""""phase":"Stop","reason":"USER_CANCELED""""))
            assertEquals("处理过程", activityLabel(turn, stopped))
            val idle = stopped.copy(isRunning = false, desktopLive = null)
            assertEquals("处理过程", activityLabel(turn, idle))
        }
    }

    @Test fun onlyCurrentRunningTurnShowsProgressDuringRefreshAndContinuation() {
        val turn = ConversationTurn("old", ConversationTurnStatus.IN_PROGRESS)
        val waiting = running.copy(activeTurnId = turn.id, needsSync = true,
            desktopLive = event(""""phase":"PostInvocation","waiting":true"""))
        assertEquals("处理中…", activityLabel(turn, waiting))
        assertEquals("处理过程", activityLabel(turn, waiting.copy(activeTurnId = null)))
        val next = running.copy(activeTurnId = "next", desktopLive = event(""""phase":"PreInvocation""""))
        assertEquals("处理过程", activityLabel(turn, next))
        assertEquals("处理中…", activityLabel(turn.copy(id = "next"), next))
    }

    @Test fun stopReceiptEndsDisplayedTurnBeforeDesktopBecomesWritable() {
        for (reason in listOf("TERMINAL_CUSTOM_HOOK", "USER_CANCELED")) {
            val stop = event(""""phase":"Stop","reason":"$reason","fullyIdle":false""")
            val syncing = running.copy(desktopLive = stop)
            assertEquals("本轮已停止", stop.label)
            assertEquals("任务详情", syncing.desktopDetailsLabel)
            assertTrue(syncing.isRunning)
            assertEquals("等待桌面同步，发送后排队", syncing.desktopInputHint(listOf(delivered)))
            val idle = syncing.copy(isRunning = false, inputRevision = "r2")
            assertEquals("任务详情", idle.desktopDetailsLabel)
            assertEquals("向 Antigravity 发送消息", idle.desktopInputHint(listOf(delivered)))
            val next = idle.copy(isRunning = true, desktopLive = event(""""phase":"PreInvocation""""))
            assertEquals("任务详情 · 运行中", next.desktopDetailsLabel)
        }
    }

    @Test fun localQueueDoesNotIndicateDesktopExecution() {
        val idle = running.copy(isRunning = false, inputRevision = "r2")
        val messages = listOf(delivered, DesktopMessage("next", null, null))
        assertEquals("任务详情", idle.desktopDetailsLabel)
        assertEquals("发送后按队列顺序提交", idle.desktopInputHint(messages))
        assertEquals("任务详情 · 运行中", running.desktopDetailsLabel)
    }

    @Test fun awaitingHookAndOngoingBackgroundWorkRemainActive() {
        for (live in listOf(event(""""phase":"PostInvocation","waiting":true"""),
                event(""""phase":"Stop","fullyIdle":false"""))) {
            val active = running.copy(desktopLive = live)
            assertEquals("任务详情 · 运行中", active.desktopDetailsLabel)
            assertEquals("发送后排队，空闲时自动提交", active.desktopInputHint(emptyList()))
        }
        for (live in listOf(event(""""phase":"Stop","fullyIdle":true"""),
                event(""""phase":"Stop","reason":"ERROR""""))) {
            assertEquals("任务详情", running.copy(desktopLive = live).desktopDetailsLabel)
        }
    }
}
