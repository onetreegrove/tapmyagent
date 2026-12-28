package com.tapmyagent.android.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectGrouperTest {
    @Test
    fun prefersActivityTimeAndFallsBackToUpdatedTime() {
        val summary = thread("1", "/workspace/mobile", 20)
        assertEquals("mobile", projectName(summary.cwd))
        assertEquals(20L, summary.effectiveRecency())
        assertEquals(10L, summary.copy(recencyAt = 10).effectiveRecency())
    }

    @Test
    fun supportsWindowsPaths() {
        assertEquals("codex", projectName("C:\\Users\\me\\codex\\"))
    }

    private fun thread(id: String, cwd: String, updatedAt: Long) = ThreadSummary(
        id = id,
        sessionId = "session-$id",
        title = id,
        preview = id,
        cwd = cwd,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        recencyAt = null,
        status = ThreadRuntimeStatus.NOT_LOADED,
        historyMode = ThreadHistoryMode.PAGINATED,
    )
}
