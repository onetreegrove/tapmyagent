package com.tapmyagent.android.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DesktopLiveTest {
    @Test fun onlyOfficialHttpsRemoteLinksAreAccepted() {
        assertEquals("https://antigravity.google.com/", officialRemoteUrl(""))
        for (url in listOf("https://antigravity.google.com/r/example?p=c%2Fthread", "https://antigravity.google/remote/example"))
            assertEquals(url, officialRemoteUrl(url))
        for (url in listOf("http://antigravity.google.com/r/x", "https://antigravity.google.com.bad/r/x",
            "https://antigravity.google.com@bad.example/r/x", "https://antigravity.google.com/remote/",
            "https://antigravity.google.com/r/../bad", "https://antigravity.google.com/r/%2e%2e/bad",
            "https://antigravity.google.com/r", "intent://example", "bad"))
            assertNull(officialRemoteUrl(url))
    }

    @Test fun controlRequiresAllCapabilities() {
        val features = setOf("desktop.control","message.submit","message.receipt")
        assertTrue(EngineCapabilities(features).supportsRequest("desktop/control"))
        for (feature in features) assertFalse(EngineCapabilities(features - feature).supportsRequest("desktop/control"))
    }

    @Test fun liveLabelsFollowNativeEvents() {
        fun parse(json: String) = Json.parseToJsonElement(json).jsonObject.desktopLive()
        assertNull(parse("{}"))
        assertNull(parse("""{"desktopLive":{"phase":"unknown","key":"stale"}}"""))
        assertEquals("执行工具 · edit_file", parse("""{"desktopLive":{"phase":"PreToolUse","tool":"edit_file"}}""")?.label)
        assertEquals(true, parse("""{"desktopLive":{"phase":"Stop","reason":"ERROR"}}""")?.failed)
        assertEquals("后台任务仍在运行", parse("""{"desktopLive":{"phase":"Stop","fullyIdle":false}}""")?.label)
    }
}
