package com.tapmyagent.android.ui.screens.chat

import androidx.compose.runtime.snapshots.Snapshot
import com.tapmyagent.android.domain.ConversationItem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPagingTest {
    @Test
    fun `首次布局锚定末尾占位项并计入加载历史按钮`() {
        assertEquals(0, chatLiveEdgeIndex(0, false))
        assertEquals(1, chatLiveEdgeIndex(0, true))
        assertEquals(1_000, chatLiveEdgeIndex(1_000, false))
        assertEquals(1_001, chatLiveEdgeIndex(1_000, true))
    }

    @Test
    fun `首屏等待所有可见回复排版并识别测量期间新增的回复`() = runTest {
        val page = ChatOpeningPage()
        assertFalse(page.needsMeasurement)
        page.startMarkdown()
        page.startMarkdown()
        val parsed = async(start = CoroutineStart.UNDISPATCHED) { page.awaitMarkdown() }
        page.finishMarkdown()
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertFalse(parsed.isCompleted)
        page.finishMarkdown()
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertTrue(parsed.isCompleted)
        assertFalse(page.needsMeasurement)

        // A new block can enter and leave composition in the same measure.
        page.startMarkdown()
        page.finishMarkdown()
        assertTrue(page.needsMeasurement)
        page.awaitMarkdown()
        assertFalse(page.needsMeasurement)
    }

    @Test fun smallStreamingDeltaIsAnimated() {
        assertEquals(OutputMotion.ANIMATE, followMotion(true, true, true, 14, 64))
        assertEquals(OutputMotion.ANIMATE, followMotion(true, true, true, 64, 64))
    }

    @Test fun distantOrUnmeasuredEndIsReachedWithoutTraversingHistory() {
        assertEquals(OutputMotion.JUMP, followMotion(true, true, true, null, 64))
        assertEquals(OutputMotion.JUMP, followMotion(true, true, true, 65, 64))
        assertEquals(OutputMotion.JUMP, returnMotion(1, 1001))
    }

    @Test fun nearbyExplicitReturnIsAnimated() {
        assertEquals(OutputMotion.ANIMATE, returnMotion(995, 1001))
    }

    @Test fun manualScrollStopsFollowingDuringAndAfterCompletion() {
        for (running in listOf(true, false)) for (distance in listOf(40, null, 400)) {
            assertEquals(OutputMotion.NONE, followMotion(false, true, running, distance, 64))
        }
    }

    @Test fun completionDoesNotMoveVisibleEnd() {
        assertEquals(OutputMotion.NONE, followMotion(true, false, false, 0, 64))
        assertEquals(OutputMotion.NONE, followMotion(true, false, true, null, 64))
    }

    @Test fun layoutChangesNeverIntroduceSpaceAfterOutput() {
        assertEquals(OutputMotion.JUMP, followMotion(true, true, false, 300, 64))
        assertEquals(OutputMotion.JUMP, followMotion(true, true, false, 2, 64))
    }

    private val a = ConversationRow.Item(ConversationItem.AgentMessage("i:a", "turn:a", "one"))
    private val b = ConversationRow.Item(ConversationItem.AgentMessage("i:b", "turn:b", "two"))
    private val rows = listOf(a, b)

    @Test fun anchorSurvivesPrependsAndOpaqueKeys() {
        val anchor = readingAnchor(rows, 2, 42, true)
        assertEquals("42:" + b.key, anchor)
        assertEquals(2, findMessage(listOf(ConversationRow.TurnActivity("0")) + rows, null, null, anchor))
    }

    @Test fun pagingControlAnchorsFirstRealMessage() {
        assertEquals("0:" + a.key, readingAnchor(rows, 0, 52, true))
        assertEquals("52:" + a.key, readingAnchor(rows, 0, 52, false))
    }

    @Test fun emptyOrEndRowsAreNotSaved() {
        assertEquals(null, readingAnchor(emptyList(), 0, 0, false))
        assertEquals(null, readingAnchor(rows, 2, 0, false))
        assertEquals(-1, findMessage(rows, null, null, null))
    }

    @Test fun explicitSearchResultOverridesSavedPosition() {
        assertEquals(1, findMessage(rows, "turn:b", "i:b", "0:" + a.key))
        assertEquals(0, findMessage(rows, "turn:a", null, "0:" + b.key))
    }

    @Test fun locateUsesBothTurnAndMessageId() {
        val extra = ConversationRow.Item(ConversationItem.AgentMessage("i:a", "turn:b", "duplicate item id"))
        assertEquals(2, findMessage(rows + extra, "turn:b", "i:a", null))
        assertEquals(-1, findMessage(rows, "turn:older", "i:a", null))
    }
}
