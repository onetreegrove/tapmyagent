package com.tapmyagent.android.ui.screens.chat

import dev.snipme.highlights.model.SyntaxLanguage
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMarkdownLayoutTest {
    @Test
    fun shortLabelsLeaveSpaceForLongStatusValuesInEitherColumn() {
        // 360 dp phone, 16 dp gutters, six full-width characters plus cell padding.
        assertArrayEquals(intArrayOf(98, 230), chatColumnWidths(intArrayOf(98, 270), 328, 98))
        assertArrayEquals(intArrayOf(230, 98), chatColumnWidths(intArrayOf(270, 98), 328, 98))
    }

    @Test
    fun wideTablesKeepReadableColumnsAndCanScrollAtLargeFontScales() {
        assertArrayEquals(
            intArrayOf(54, 136, 136, 136),
            chatColumnWidths(intArrayOf(54, 180, 160, 240), 288, 136),
        )
    }

    @Test
    fun narrowTablesFillTheViewportWithoutRoundingOverflow() {
        assertEquals(329, chatColumnWidths(intArrayOf(36, 52, 100), 329, 104).sum())
        assertArrayEquals(intArrayOf(164, 165), chatColumnWidths(intArrayOf(300, 400), 329, 104))
    }

    @Test
    fun tableKeepsMarkdownCellsAndEscapedPipes() {
        val content = """
            | 名称 | 状态 |
            | --- | --- |
            | **项目** | [说明](https://example.org) |
            | a\|b | 正常 |
        """.trimIndent()
        val table = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(content).children.single()
        val rows = chatTableRows(table).map { row ->
            row.map { content.substring(it.startOffset, it.endOffset).trim() }
        }
        assertEquals(
            listOf(
                listOf("名称", "状态"),
                listOf("**项目**", "[说明](https://example.org)"),
                listOf("a\\|b", "正常"),
            ),
            rows,
        )
    }

    @Test
    fun plainTextStaysNeutralAndOnlyKnownLanguagesGetHighlighted() {
        listOf(null, "", "  ", "text", "txt", "plaintext", "url", "console", "other").forEach {
            assertNull(chatCodeLanguage(it))
        }
        assertEquals(SyntaxLanguage.KOTLIN, chatCodeLanguage("Kotlin"))
        assertEquals(SyntaxLanguage.SHELL, chatCodeLanguage(" bash title=Example"))
        assertEquals(SyntaxLanguage.PYTHON, chatCodeLanguage("py"))
    }
}
