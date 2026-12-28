package com.tapmyagent.android.ui.screens.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.tapmyagent.android.data.local.ReadingTranscript
import com.tapmyagent.android.domain.*
import com.tapmyagent.android.ui.components.DraftEditor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ReadingToolsTest {
    private fun turn(id: String) = ConversationTurn(id, ConversationTurnStatus.COMPLETED, listOf(
        ConversationItem.UserMessage("q", id, listOf(UserMessagePart.Text("question"))),
        ConversationItem.Reasoning("hidden", id, listOf("private"), listOf("private")),
        ConversationItem.AgentMessage("answer", id, "answer $id"),
    ))
    private fun chat(count: Int) = ConversationState("server", "engine", "thread", "title", "/path",
        ConversationHistory((1..count).map { turn(it.toString()) }), isRunning = true, inputRevision = "secret")

    @Test fun offlineTranscriptHasNoToolOrRuntimeState() {
        val raw = Json.encodeToString(ReadingTranscript.capture(chat(2)))
        assertFalse(raw.contains("private"))
        assertFalse(raw.contains("secret"))
        val restored = Json.decodeFromString<ReadingTranscript>(raw).restore("server", "engine", "thread")
        assertEquals(listOf("question", "answer 1", "question", "answer 2"), restored.items.map { it.publicText() })
        assertTrue(restored.isViewOnly && restored.needsSync)
        assertFalse(restored.isRunning)
        assertNull(restored.inputRevision)
    }

    @Test fun offlineCacheKeepsMostRecentTurnsInOrder() {
        val cached = ReadingTranscript.capture(chat(80))
        assertEquals(60, cached.turns.size)
        assertEquals("21", cached.turns.first().id)
        assertEquals("80", cached.turns.last().id)
    }

    @Test fun cacheDoesNotReopenUntilConnectedAndVisible() {
        val state = ChatUiState(conversation = chat(1), isLoading = false, fromCache = true)
        assertTrue(state.shouldReopen(true, ConnectionStatus.Connected))
        assertFalse(state.shouldReopen(false, ConnectionStatus.Connected))
        assertFalse(state.shouldReopen(true, ConnectionStatus.Disconnected))
        assertFalse(state.copy(fromCache = false).shouldReopen(true, ConnectionStatus.Connected))
    }

    @Test fun editorReplacesSelectionAndRestoresItsCursor() {
        val original = TextFieldValue("abc", TextRange(1, 2))
        val editor = DraftEditor(original)
        editor.insert("你好")
        assertEquals("a你好c", editor.value.text)
        assertEquals(3, editor.value.selection.end)
        editor.move(true)
        assertEquals(original, editor.value)
        editor.move(false)
        assertEquals("a你好c", editor.value.text)
    }

    @Test fun editsClearRedoAndResetIsolatesDrafts() {
        val editor = DraftEditor(TextFieldValue(""))
        editor.insert("old")
        editor.move(true)
        editor.insert("new")
        assertFalse(editor.canRedo)
        editor.reset(TextFieldValue("next"))
        assertFalse(editor.canUndo)
        editor.move(true)
        assertEquals("next", editor.value.text)
    }

    @Test fun cursorMovesDoNotBecomeEdits() {
        val editor = DraftEditor(TextFieldValue("abc"))
        editor.edit(TextFieldValue("abc", TextRange(2)))
        assertFalse(editor.canUndo)
    }

    @Test fun processLabelsReflectActualTurnStatus() {
        assertEquals("处理失败", activityLabel(turn("1").copy(status = ConversationTurnStatus.FAILED)))
        assertEquals("处理中…", activityLabel(turn("2").copy(status = ConversationTurnStatus.IN_PROGRESS)))
    }

    @Test fun readableCopyPreservesLiteralCode() {
        val source = "```python\n2 ** 3\n## comment\n```\n`a ** b`"
        assertEquals("2 ** 3\n## comment\na ** b", readableText(source))
    }

    @Test fun cachedTranscriptExcludesCommentary() {
        val turn = turn("t")
        val hidden = ConversationItem.AgentMessage("c", "t", "inside", AgentMessagePhase.COMMENTARY)
        val chat = chat(1).copy(history = ConversationHistory(listOf(turn.copy(items = turn.items + hidden))))
        assertFalse(Json.encodeToString(ReadingTranscript.capture(chat)).contains("inside"))
    }

    @Test fun readableCopyStripsCommonFormatting() {
        assertEquals("结果\n打开项目", readableText("## **结果**\n[打开项目](file:///path)"))
    }
}
