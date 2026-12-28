package com.tapmyagent.android.ui.screens.proxies

import com.tapmyagent.android.data.remote.SshHostKeyVerificationException
import com.tapmyagent.android.domain.ProxyConfiguration
import com.tapmyagent.android.domain.ProxyProfile
import com.tapmyagent.android.domain.SshAuthentication
import com.tapmyagent.android.domain.SshHostKeyRecord
import com.tapmyagent.android.domain.hostKeyConfirmation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyEditorDraftTest {
    private val key = SshHostKeyRecord("mac", 22, "ssh-ed25519", "fingerprint", 1L)
    private val saved = ProxyProfile(
        "id", "Mac", 1, ProxyConfiguration.Ssh("mac", 22, "user", SshAuthentication.PASSWORD), true, key,
    )
    private val editor = ProxyEditorUiState(
        isEditing = true, isLoading = false, type = ProxyType.SSH, host = "mac",
        port = "22", sshUsername = "user", sshAuthentication = SshAuthentication.PASSWORD,
        testServerId = "target", sshHostKey = key,
    )

    @Test
    fun serverTestSurfacesUnknownAndChangedKeysWithoutTrustingOtherErrors() {
        val unknown = Exception(SshHostKeyVerificationException.Unknown(key)).hostKeyConfirmation()
        assertEquals(key, unknown?.observed)
        assertNull(unknown?.previous)
        val next = key.copy(sha256Fingerprint = "next")
        val change = Exception(SshHostKeyVerificationException.Changed(key, next)).hostKeyConfirmation()
        assertEquals(key, change?.previous)
        assertEquals(next, change?.observed)
        assertNull(Exception("timeout").hostKeyConfirmation())
    }

    @Test
    fun testUsesCurrentFormAndDoesNotCarryTrustOrPasswordToAnotherEndpoint() {
        val changed = editor.copy(host = "other", port = "2222", credential = "new")
        val prepared = changed.draft().prepare(saved)
        val target = prepared.profile.configuration as ProxyConfiguration.Ssh
        assertEquals("other", target.host)
        assertEquals(2222, target.port)
        assertEquals("new", prepared.credential)
        assertNull(prepared.profile.sshHostKey)
        assertFalse(prepared.reuseCredential)
        assertTrue(runCatching { changed.copy(credential = "").draft().prepare(saved) }.isFailure)
        assertTrue(editor.draft().prepare(saved).reuseCredential)
    }

    @Test
    fun newProxyCanTestWithConfirmedKeyBeforeSaving() {
        val fresh = editor.copy(isEditing = false, credential = "test")
        assertTrue(fresh.canTest)
        assertEquals(key, fresh.draft().prepare(null).profile.sshHostKey)
        assertNull(fresh.copy(sshHostKey = null).draft().prepare(null).profile.sshHostKey)
        assertFalse(fresh.copy(testServerId = null).canTest)
    }
}
