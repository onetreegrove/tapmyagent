package com.tapmyagent.android.ui.screens.servers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerEditorUiStateTest {
    @Test
    fun addingServerRequiresPairingCode() {
        val state = ServerEditorUiState(
            isEditing = false,
            name = "Office Server",
            endpoint = "wss://gateway.example.com",
        )

        assertFalse(state.canSave)
        assertTrue(state.copy(pairingCode = "a".repeat(32)).canSave)
    }

    @Test
    fun editingServerNeverNeedsDeviceCredentialInTheForm() {
        val state = ServerEditorUiState(
            isEditing = true,
            name = "Office Server",
            endpoint = "wss://gateway.example.com",
            isReady = true,
            isLoading = false,
        )

        assertTrue(state.pairingCode.isEmpty())
        assertTrue(state.canSave)
        assertTrue(state.canTest)
    }

    @Test
    fun editingServerCannotSaveBeforeProfileLoads() {
        val state = ServerEditorUiState(
            isEditing = true,
            name = "Office Server",
            endpoint = "wss://gateway.example.com",
        )

        assertFalse(state.canSave)
    }

    @Test
    fun testingConnectionDoesNotRequireServerName() {
        val state = ServerEditorUiState(
            isEditing = false,
            endpoint = "wss://gateway.example.com",
            pairingCode = "a".repeat(32),
        )

        assertTrue(state.canTest)
        assertFalse(state.canSave)
    }

    @Test
    fun testingAndSavingAreMutuallyExclusive() {
        val ready = ServerEditorUiState(
            isEditing = false,
            name = "Office Server",
            endpoint = "wss://gateway.example.com",
            pairingCode = "a".repeat(32),
        )

        assertFalse(ready.copy(isTesting = true).canSave)
        assertFalse(ready.copy(isSaving = true).canTest)
    }
}
