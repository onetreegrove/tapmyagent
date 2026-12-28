package com.tapmyagent.android

import org.junit.Assert.*
import org.junit.Test

class PreviewCrashTest {
    @Test fun reportContainsFramesWithoutMessagesOrFilePaths() {
        val cause = IllegalStateException("secret-token").apply {
            stackTrace = arrayOf(StackTraceElement("com.tapmyagent.android.Editor", "load", "/private/path", 12))
        }
        val report = crashSummary(RuntimeException("draft-content", cause))
        assertTrue(report.contains("IllegalStateException"))
        assertTrue(report.contains("Editor.load#12"))
        assertFalse(report.contains("secret-token"))
        assertFalse(report.contains("draft-content"))
        assertFalse(report.contains("/private/path"))
    }
}
