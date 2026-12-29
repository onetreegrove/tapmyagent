package com.tapmyagent.android

import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    @Test fun verifyReleaseIdentity() {
        val key = java.io.File("src/main/res/raw/update_public.pem").readLines()
            .filterNot { it.startsWith("---") }.joinToString("")
        val sig = java.util.Base64.getDecoder().decode(java.io.File("../../tests/update-fixture.sig").readText())
        assertTrue(validManifest(key, """{"test":true}""".toByteArray(), sig))
        assertFalse(validManifest(key, """{"test":false}""".toByteArray(), sig))
        assertEquals(200003L, updateCode("v0.2.0-rc.3"))
        assertEquals(200099L, updateCode("v0.2.0"))
        assertEquals(-1L, updateCode("v0.2.0-rc.99"))
    }

    @Test fun channelAndDowngradeGuard() {
        assertFalse(acceptsUpdate(100, 101, true, false))
        assertTrue(acceptsUpdate(100, 101, true, true))
        assertTrue(acceptsUpdate(100, 199, false, true))
        assertFalse(acceptsUpdate(199, 199, false, false))
        assertFalse(acceptsUpdate(199, 101, true, true))
    }
}
