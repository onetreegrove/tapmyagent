package com.tapmyagent.android.ui.components

import com.tapmyagent.android.domain.ConnectionStatus
import com.tapmyagent.android.domain.UserFacingError
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerSelectorTest {
    @Test
    fun serverSettingsOnlyEnabledWhileConnected() {
        assertTrue(isServerSettingsEnabled(ConnectionStatus.Connected))
        assertFalse(isServerSettingsEnabled(ConnectionStatus.Connecting))
        assertFalse(isServerSettingsEnabled(ConnectionStatus.Disconnected))
        assertFalse(isServerSettingsEnabled(ConnectionStatus.Failed(UserFacingError("连接失败"))))
    }
}
