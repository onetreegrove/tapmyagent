package com.tapmyagent.android.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ActivityCatalogTest {
    private val project = """{"key":"p:1","projectId":"1","name":"Renamed","path":"/demo","folders":["/demo","/repo"],"count":5,"lastActiveAt":3}"""
    private val summary = """{"id":"t","sessionId":"t","name":"demo","cwd":"/repo","preview":"","projectKey":"p:1","timeKey":"t:older",
        "projectName":"Renamed","createdAt":1,"updatedAt":2,"recencyAt":3,"status":{"type":"idle"}}"""
    private fun parse(json: String, groupKey: String? = null, cursor: String? = null) =
        Json.parseToJsonElement(json).jsonObject.activityPage(groupKey, cursor)

    @Test fun catalogKeepsProjectIdentityAcrossRootsAndPages() {
        val first = parse("""{"snapshotId":"v1","projects":[$project],"times":[{"key":"t:older","count":5}],"missingDraftIds":["x"],"focus":$summary,"data":[],"nextCursor":"next"}""")
        assertEquals(listOf("/demo", "/repo"), first.projects.single().folders)
        assertEquals("Renamed", first.focus?.projectName)
        assertEquals("p:1", first.focus?.projectKey)
        assertEquals("next", first.nextCursor)
        assertEquals("更早", first.times.single().name)
        assertEquals(setOf("x"), first.missingDraftIds)
        assertEquals(first.focus, parse("""{"snapshotId":"v1","data":[$summary]}""", "t:older").data.single())
        val page = parse("""{"snapshotId":"v1","data":[$summary,$summary]}""", "p:1")
        assertEquals(first.focus, page.data.single())
        assertNull(page.nextCursor)
    }

    @Test fun rejectsResetAndMismatchedPagesBeforeParsingRows() {
        assertThrows(ActivitySnapshotChanged::class.java) {
            parse("""{"snapshotId":"v2","reset":true,"data":[]}""")
        }
        assertThrows(ActivitySnapshotChanged::class.java) {
            Json.parseToJsonElement("""{"snapshotId":"v2","data":[]}""").jsonObject.activityPage("p:1", null, "v1")
        }
    }

    @Test fun rejectsInconsistentCountsAndWrongDatePage() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"snapshotId":"v1","projects":[$project],"times":[{"key":"t:today","count":4}],"missingDraftIds":[],"data":[]}""")
        }
        assertThrows(IllegalArgumentException::class.java) { parse("""{"snapshotId":"v1","data":[$summary]}""", "t:today") }
    }

    @Test fun rejectsDuplicateProjectsWrongGroupOrLoopingCursor() {
        assertThrows(IllegalArgumentException::class.java) { parse("""{"snapshotId":"v1","projects":[$project,$project],"data":[]}""") }
        assertThrows(IllegalArgumentException::class.java) { parse("""{"snapshotId":"v1","data":[$summary]}""", "other") }
        assertThrows(IllegalArgumentException::class.java) { parse("""{"snapshotId":"v1","data":[],"nextCursor":"a"}""", cursor = "a") }
    }
}
