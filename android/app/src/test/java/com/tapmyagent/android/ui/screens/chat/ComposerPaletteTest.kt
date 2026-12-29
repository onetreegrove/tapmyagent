package com.tapmyagent.android.ui.screens.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.tapmyagent.android.domain.FeatureEntry
import com.tapmyagent.android.domain.FeatureKind
import com.tapmyagent.android.domain.UserInputPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPaletteTest {
    @Test
    fun desktopCompletionIsIndependentOfFullRuntime() {
        val caps = com.tapmyagent.android.domain.EngineCapabilities(
            setOf("message.receipt", "message.submit", "input.paths", "input.slashSkills"),
        )
        fun token(text: String) = com.tapmyagent.android.ui.projects.desktopToken(
            TextFieldValue(text, TextRange(text.length)), caps,
        )
        assertTrue(!caps.runtimeTools && !caps.shell)
        assertTrue(caps.supportsRequest("input/paths") && caps.supportsRequest("input/slashSkills"))
        assertEquals("src", token("看 @src")?.query)
        assertEquals("build", token("/build")?.query)
        assertNull(token("/tmp/file"))
        assertNull(token("看 /build"))
        assertNull(token("!pwd"))
        assertNull(token("$"))
        assertTrue(!com.tapmyagent.android.domain.EngineCapabilities(setOf("input.paths")).supportsRequest("input/paths"))
    }

    @Test
    fun nativeCommandsFollowEngineFeatures() {
        val caps = com.tapmyagent.android.domain.EngineCapabilities(setOf("runtime.full", "thread.review", "input.files"))
        assertEquals(listOf(ComposerCommand.REVIEW), composerCommands(caps))
        assertTrue(caps.mentions && !caps.skills && !caps.shell)
        assertTrue(composerCommands(com.tapmyagent.android.domain.EngineCapabilities(setOf("message.submit"))).isEmpty())
    }

    @Test
    fun fileInsertionPreservesFollowingTextAndClosesPalette() {
        val input = "看 @doc 然后修改"
        val next = insertProjectPath(input, requireNotNull(activeComposerToken(input, 6)), "my docs/")
        assertEquals("看 @\"my docs/\" 然后修改", next.text)
        assertNull(activeComposerToken(next.text, next.selection.start))
    }

    @Test
    fun `识别末尾快捷输入并移除令牌`() {
        val input = "请处理这个问题 ${'$'}des"
        val token = requireNotNull(activeComposerToken(input))

        assertEquals('$', token.trigger)
        assertEquals("des", token.query)
        assertEquals("请处理这个问题", removeActiveComposerToken(input, token))
    }

    @Test
    fun `在光标处插入 Skill 触发符`() {
        val value = TextFieldValue("请处理问题", selection = TextRange(3))

        val result = insertComposerTrigger(value, '$')

        assertEquals("请处理 ${'$'}问题", result.text)
        assertEquals(5, result.selection.start)
        assertEquals("", requireNotNull(activeComposerToken(result.text, result.selection.start)).query)
    }

    @Test
    fun `Skill 和提及按触发符过滤`() {
        val resources = listOf(
            entry(FeatureKind.SKILL, "design"),
            entry(FeatureKind.APP, "docs"),
        )

        val skills = composerPaletteEntries(ComposerToken(0, 4, '$', "des"), resources)
        val mentions = composerPaletteEntries(ComposerToken(0, 4, '@', "doc"), resources)

        assertTrue((skills.single() as ComposerPaletteEntry.Resource).input is UserInputPart.Skill)
        assertTrue((mentions.single() as ComposerPaletteEntry.Resource).input is UserInputPart.Mention)
    }

    @Test
    fun `快捷短语仅从工具菜单打开`() {
        val entries = composerPaletteEntries(ComposerToken(0, 5, '/', "phra"), emptyList())

        assertTrue(entries.isEmpty())
    }

    @Test
    fun `仅将首字符感叹号识别为 Shell 模式`() {
        assertTrue(isShellCommandInput("!git status"))
        assertEquals("git status", shellCommandFromInput("!  git status  "))
        assertNull(shellCommandFromInput("!   "))
        assertTrue(!isShellCommandInput("请解释 !git status"))
        assertTrue(!isShellCommandInput(" !git status"))
    }

    @Test
    fun `Shell 模式只能从无内容输入进入`() {
        assertNull(shellModeEntryBlockReason("", attachmentCount = 0))
        assertNull(shellModeEntryBlockReason("   ", attachmentCount = 0))
        assertEquals(
            "Shell 模式只能从空输入开始",
            shellModeEntryBlockReason("普通消息", attachmentCount = 0),
        )
        assertEquals(
            "进入 Shell 模式前请先移除附件",
            shellModeEntryBlockReason("", attachmentCount = 1),
        )
    }

    @Test
    fun `退出 Shell 模式保留命令文本`() {
        assertEquals("git status", messageAfterExitingShellMode("!git status"))
        assertEquals("", messageAfterExitingShellMode("!"))
    }

    @Test
    fun `Shell 模式拒绝运行中任务和附件`() {
        assertEquals(
            "当前任务结束后才能执行 Shell 命令",
            shellCommandBlockReason("!pwd", attachmentCount = 0, isRunning = true),
        )
        assertEquals(
            "Shell 命令不能包含附件",
            shellCommandBlockReason("!pwd", attachmentCount = 1, isRunning = false),
        )
        assertNull(shellCommandBlockReason("!pwd", attachmentCount = 0, isRunning = false))
        assertNull(shellCommandBlockReason("普通消息", attachmentCount = 1, isRunning = true))
    }

    @Test
    fun `Shell 使用感叹号入口`() {
        val entries = composerPaletteEntries(ComposerToken(0, 3, '/', "she"), emptyList())

        assertTrue(entries.isEmpty())
    }

    @Test
    fun mentionPaletteCanReachPluginsAfterFirstEightApps() {
        val resources = (1..12).map { entry(FeatureKind.APP, "app-$it") } +
            entry(FeatureKind.PLUGIN, "tools").copy(metadata = mapOf("mentionPath" to "plugin://tools@market"))
        val all = composerPaletteEntries(activeComposerToken("@"), resources)
        assertEquals(13, all.size)
        val matched = composerPaletteEntries(activeComposerToken("@tools"), resources)
        assertEquals(all.last(), matched.single())
        assertEquals(UserInputPart.Mention("tools", "plugin://tools@market"),
            (matched.single() as ComposerPaletteEntry.Resource).input)
    }

    private fun entry(kind: FeatureKind, title: String) = FeatureEntry(
        kind = kind,
        id = title,
        title = title,
        description = "$title description",
        enabled = true,
        installed = true,
        metadata = mapOf("accessible" to "true"),
        rawJson = "{}",
    )
}
