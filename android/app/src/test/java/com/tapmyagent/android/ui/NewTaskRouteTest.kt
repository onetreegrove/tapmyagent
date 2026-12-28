package com.tapmyagent.android.ui

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class NewTaskRouteTest {
    @Test
    fun projectContextSurvivesSerialization() {
        val route = NewTaskRoute(
            serverId = "server-1",
            cwd = "/home/user/Idea Projects/tapmyagent",
        )

        val restored = Json.decodeFromString<NewTaskRoute>(Json.encodeToString(route))

        assertEquals(route, restored)
    }
}
