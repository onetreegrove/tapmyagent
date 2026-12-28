package com.tapmyagent.android.domain

import org.junit.Test
import org.junit.Assert.*

class DesktopPairingTest {
    @Test fun onlySecureGatewayRootsAreAllowed() {
        val port = com.tapmyagent.android.BuildConfig.MAC_PORT
        assertEquals("wss://mac.local:$port", validateMacEndpoint(" wss://mac.local:$port/ "))
        listOf("ws://mac:$port", "wss://mac:0", "wss://mac:$port/agy", "wss://mac:$port?debug", "wss://user@mac:$port").forEach {
            assertTrue(runCatching { validateMacEndpoint(it) }.isFailure)
        }
    }
    @Test fun neverUseAnExistingDeviceCredentialAsAPairingCode() {
        val code = "a".repeat(32)
        assertEquals(code, validatePairingCode(" $code "))
        assertTrue(runCatching { validatePairingCode(code + code) }.isFailure)
        assertTrue(runCatching { validatePairingCode("z".repeat(32)) }.isFailure)
    }
}
