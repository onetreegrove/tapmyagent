package com.tapmyagent.android.domain

import org.junit.Test
import org.junit.Assert.*

class DesktopPairingTest {
    @Test fun onlySecureGatewayRootsAreAllowed() {
        assertEquals("wss://lab.test", validateGatewayRoot("wss://lab.test"))
        val port = 17443
        assertEquals("wss://mac.local:$port", validateGatewayRoot(" wss://mac.local:$port/ "))
        listOf("ws://mac:$port", "wss://mac:0", "wss://mac:$port/engines/example", "wss://mac:$port?debug", "wss://user@mac:$port").forEach {
            assertTrue(runCatching { validateGatewayRoot(it) }.isFailure)
        }
    }
    @Test fun neverUseAnExistingDeviceCredentialAsAPairingCode() {
        val code = "a".repeat(32)
        assertEquals(code, validatePairingCode(" $code "))
        assertTrue(runCatching { validatePairingCode(code + code) }.isFailure)
        assertTrue(runCatching { validatePairingCode("z".repeat(32)) }.isFailure)
    }
}
