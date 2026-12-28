package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.ConversationItem
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePayloadTest {
    @Test
    fun audioBetweenTextAndImageDoesNotBreakThePage() {
        val result = Json.parseToJsonElement(
            """
            {"data":[{"turnId":"t","item":{
                "type":"dynamicToolCall","id":"item","tool":"voice","status":"completed",
                "contentItems":[{"type":"inputText","text":"ok"},{"type":"inputAudio","audioUrl":"data:audio/wav;base64,AAAA"},
                {"type":"inputImage","imageUrl":"image"}]
            }}]}
            """,
        ).jsonObject
        val activity = ProtocolMapper.threadItemPage(result, "t").data.single() as ConversationItem.Activity
        assertEquals("ok\n[音频]\n[图片]", activity.details)
        assertFalse(activity.technicalDetails.orEmpty().contains("base64"))
    }

    @Test
    fun unknownNegativeAndOversizeFilesNeverStartReading() = runTest {
        var reads = 0
        for (transfer in RemoteTransfer.entries) {
            for (size in listOf(null, -1L, transfer.limitBytes + 1, Long.MAX_VALUE)) {
                val result = runCatching { transfer.readChecked(size) { reads++; "" } }
                assertTrue(result.exceptionOrNull() is ProtocolException)
            }
        }
        assertEquals(0, reads)
    }

    @Test
    fun sizeAtLimitIsAllowedAndGrowthIsCheckedAgain() = runTest {
        for (transfer in RemoteTransfer.entries) {
            assertEquals("YQ==", transfer.readChecked(transfer.limitBytes) { "YQ==" })
        }
        val preview = RemoteTransfer.PREVIEW
        val result = runCatching { preview.readChecked(1L) { "AAAA".repeat((preview.limitBytes / 3 + 1).toInt()) } }
        assertTrue(result.exceptionOrNull() is ProtocolException)
    }
}
