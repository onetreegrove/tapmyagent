package com.tapmyagent.android.ui.screens.home

import com.tapmyagent.android.domain.*
import com.tapmyagent.android.ui.components.unlistedThreadDrafts
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ActivityRowsTest {
    private val today = ActivityTime("t:today", 3)
    private val older = ActivityTime("t:older", 1)
    private fun project(id: String) = ActivityProject(id, id, "same", "/root", listOf("/root"), 2, 1)
    private fun thread(id: String, project: String, at: Long, time: ActivityTime = today) = ThreadSummary(
        id, id, id, "", "/root", 1, at, null, ThreadRuntimeStatus.IDLE, ThreadHistoryMode.PAGINATED,
        projectKey = project, timeKey = time.key,
    )
    private val a = thread("recent", "a", 4)
    private val b = thread("other", "b", 3)
    private val active = thread("active", "a", 1, older)
    private val feed = ThreadFeed(
        threads = listOf(a, b), focus = active,
        projects = listOf(project("a"), project("b")), times = listOf(today, older),
        pages = mapOf("a" to GroupFeed(listOf(a), "a2"), "b" to GroupFeed(listOf(b), "b2"),
            today.key to GroupFeed(listOf(a), "t2"), older.key to GroupFeed(listOf(active))),
    )

    @Test fun encryptedFeedPayloadIncludesBothPageDepthsAndStableKeys() {
        val payload = Json.encodeToString(feed)
        assertEquals(feed, Json.decodeFromString<ThreadFeed>(payload))
    }

    @Test fun knownSnapshotKeepsFurtherPagesAndCursorsWhileRefreshingFocus() {
        val old = feed.copy(snapshotId = "v1")
        val catalog = ActivityPage(listOf(a), null, old.projects, old.times, b, emptySet(), "v1")
        val refreshed = old.refreshed(catalog, old.window)
        assertEquals(old.pages, refreshed.pages)
        assertEquals(b, refreshed.focus)
        assertEquals("t2", refreshed.pages[today.key]?.nextCursor)
    }

    @Test fun localMidnightsAccountForSummerAndWinterTime() {
        val zone = ZoneId.of("America/Los_Angeles")
        val spring = ActivityWindow.local(zone, LocalDate.of(2026, 3, 9))
        val fall = ActivityWindow.local(zone, LocalDate.of(2026, 11, 2))
        assertEquals(23 * 3600L, spring.dayStarts[0] - spring.dayStarts[1])
        assertEquals(25 * 3600L, fall.dayStarts[0] - fall.dayStarts[1])
        assertEquals(listOf(9, 8, 3, 8), spring.dayStarts.map { java.time.Instant.ofEpochSecond(it).atZone(zone).dayOfMonth })
        assertNotEquals(spring, ActivityWindow.local(ZoneId.of("Asia/Shanghai"), LocalDate.of(2026, 3, 9)))
    }

    @Test fun independentHeaderVisibilityCountsAndCursors() {
        val rows = feed.rows(false, setOf(today.key), active.id)
        assertEquals(listOf("group:t:today", "thread:recent", "more:t:today", "group:t:older"), rows.map { it.key })
        val more = rows.filterIsInstance<ActivityRow.More>().single()
        assertEquals(2, more.remaining)
        assertEquals("t2", more.page?.nextCursor)
        assertEquals(3, (rows.first() as ActivityRow.Header).group.count)
        val projects = feed.rows(true, setOf("a", "b"), active.id)
        assertEquals(listOf("group:a","thread:recent","thread:active","group:b","thread:other","more:b"), projects.map { it.key })
        assertEquals("b2", projects.filterIsInstance<ActivityRow.More>().single().page?.nextCursor)
        assertEquals("a2", feed.pages["a"]?.nextCursor)
        assertEquals(1, feed.rows(false, setOf(older.key), active.id).count { it.key == "thread:active" })
    }

    @Test fun collapseAllAndExplicitChoicesOverrideAutoFocusInBothViews() {
        val history = HomeUiState(recentFeed = feed, selected = active.id)
        assertEquals(setOf(today.key, older.key), history.expanded)
        val closed = history.chooseGroups(history.groups, false)
        assertTrue(closed.expanded.isEmpty())
        assertTrue(feed.rows(false, closed.expanded, active.id).all { it is ActivityRow.Header })
        val projects = closed.copy(byProject = true)
        assertEquals(setOf("a"), projects.expanded)
        val opened = projects.chooseGroups(projects.groups, true)
        assertEquals(setOf("a", "b"), opened.expanded)
        val restored = HomeUiState(recentFeed = feed, selected = active.id, choices = opened.choices)
        assertTrue(restored.expanded.isEmpty())
        assertEquals(setOf("a","b"), restored.copy(byProject = true).expanded)
        assertTrue(opened.chooseGroups(projects.groups, false).expanded.isEmpty())
    }

    @Test fun searchOpensMatchesTemporarilyAndLeavesUserChoicesIntact() {
        val recent = HomeUiState(recentFeed = feed, byProject = true).chooseGroups(listOf(project("b")), true)
        val search = recent.copy(filter = ThreadFilter("query"), filteredFeed = feed)
        assertEquals(setOf("a","b"), search.expanded)
        val collapsed = search.chooseGroups(search.groups, false)
        assertTrue(collapsed.expanded.isEmpty())
        assertEquals(setOf("b"), collapsed.copy(filter = ThreadFilter()).expanded)
        assertEquals(recent.choices, collapsed.choices)
    }

    @Test fun emptySearchNeverModifiesEitherViewsPreferences() {
        for (byProject in listOf(false, true)) {
            val state = HomeUiState(recentFeed = feed, byProject = byProject, selected = active.id)
            val search = state.copy(filter = ThreadFilter(searching = true), filteredFeed = feed)
            val closed = search.chooseGroups(search.groups, false)
            assertTrue(closed.expanded.isEmpty())
            assertEquals(state.expanded, closed.copy(filter = ThreadFilter()).expanded)
            assertEquals(state.choices, closed.choices)
            assertFalse(search.filter.copy(searchTerm = "  ").isRecent)
        }
    }

    @Test fun onlyChangesOfTheSelectedEngineTriggerReloads() = runTest {
        val changes = flowOf(
            mapOf("a" to 2L), mapOf("a" to 2L, "b" to 1L), mapOf("a" to 3L, "b" to 1L),
            mapOf("a" to 3L, "b" to 2L), mapOf("a" to 4L, "b" to 2L),
        )
        assertEquals(listOf(3L, 4L), changes.revisionsFor("a").toList())
        assertEquals(listOf(1L, 2L), changes.revisionsFor("b").toList())
        assertTrue(changes.revisionsFor("c").toList().isEmpty())
    }

    @Test fun collapsedOrUnpagedThreadDraftStaysInGroup() {
        val draft = DraftSummary(DraftKey("mac", DraftTarget.Thread("active")), "", "", "/root", 0, 0, "1")
        for (mode in listOf(false,true)) {
            assertTrue(feed.rows(mode, emptySet(), null).none { it is ActivityRow.Thread })
            assertTrue(unlistedThreadDrafts(feed.missingDraftIds, listOf(draft)).isEmpty())
        }
        assertEquals(listOf(draft), unlistedThreadDrafts(setOf("active"), listOf(draft)))
    }

    @Test fun refreshRetainsGroupDepthButInvalidatesCursorsOnDateChange() {
        val page = ActivityPage(feed.threads, null, feed.projects, feed.times, active, emptySet(), "v2")
        val sameDay = feed.refreshed(page, feed.window)
        assertTrue(sameDay.pages.values.all { it.stale })
        assertEquals(listOf(a), sameDay.pages[today.key]?.threads)
        val next = feed.window.copy(dayStarts = feed.window.dayStarts.map { it + 86400 })
        assertTrue(feed.refreshed(page, next).pages.isEmpty())
    }

    @Test fun failedGroupReloadNeverDuplicatesArchivedDraftInEitherView() {
        val page = ActivityPage(listOf(b), null, feed.projects, feed.times, null, setOf(a.id), "after")
        val after = feed.refreshed(page, feed.window)
        val failed = after.copy(pages = after.pages.mapValues { (_, p) -> p.copy(failed = true) })
        val draft = DraftSummary(DraftKey("mac", DraftTarget.Thread(a.id)), "", "", "/root", 0, 0, "1")
        assertEquals(listOf(draft), unlistedThreadDrafts(failed.missingDraftIds, listOf(draft)))
        for (byProject in listOf(false, true)) {
            val rows = failed.rows(byProject, failed.pages.keys, a.id)
            assertTrue(rows.none { it.key == "thread:" + a.id })
            assertTrue(rows.any { it is ActivityRow.More && it.page?.failed == true })
        }
    }

    @Test fun invalidationRetainsRequestedDepthWithoutReusingOldCursors() {
        val loaded = List(40) { thread("id$it", "a", it.toLong()) }
        val loading = GroupFeed(loaded, "expired").requesting(more = true)
        val prior = feed.copy(pages = feed.pages + ("a" to loading))
        val page = ActivityPage(listOf(a), null, feed.projects, feed.times, null, emptySet(), "after")
        val next = prior.refreshed(page, feed.window)
        assertEquals("after", next.snapshotId)
        val retry = next.pages.getValue("a")
        assertEquals(listOf(a), retry.threads)
        assertTrue(retry.stale)
        assertNull(retry.nextCursor)
        assertEquals(60, retry.requesting(more = false).targetSize)
        assertEquals(60, retry.copy(failed = true).requesting(more = true).targetSize)
        assertEquals(20, next.pages.getValue("b").requesting(false).targetSize)
    }

    @Test fun projectDraftSurvivesReorderedRootsAndMissingProjectWithoutCrossingEngines() {
        val server = ServerProfile(GatewayProfile("host", "Local", "wss://mac", "d", null),
            Engine("custom", "Custom", "agent-v1", "online", emptySet()))
        val key = projectDraftKey(server.id, server.webSocketUrl, "/old", "a")
        val draft = DraftSummary(key, "draft", "", "/old", 0, 1, "1")
        val other = draft.copy(key = key.copy(serverId = "host.other"))
        val state = HomeUiState(servers = listOf(server), activeServerId = server.id,
            drafts = listOf(draft, other), recentFeed = feed)
        assertEquals(project("a"), state.draftProject(draft))
        assertNull(state.draftProject(other))
        val deleted = state.copy(recentFeed = ThreadFeed())
        assertNull(deleted.draftProject(draft))
        assertEquals(listOf(draft), deleted.activeDrafts)
    }

    @Test fun emptyProjectIsStillCollapsible() {
        val group = project("empty").copy(count = 0)
        val empty = ThreadFeed(projects = listOf(group))
        assertEquals(1, empty.rows(true, emptySet(), null).size)
        val rows = empty.rows(true, setOf(group.key), null)
        assertEquals(group, (rows.first() as ActivityRow.Header).group)
        assertEquals(0, (rows.last() as ActivityRow.More).group.count)
    }

    @Test fun movingThreadAcrossExpandedGroupsNeverDuplicatesItsListKey() {
        val old = thread("moving", "a", 3)
        val current = old.copy(projectKey = "b", timeKey = older.key)
        val moved = feed.copy(threads = listOf(current), pages = mapOf(
            "a" to GroupFeed(listOf(old), stale = true), "b" to GroupFeed(listOf(current)),
            today.key to GroupFeed(listOf(old), stale = true), older.key to GroupFeed(listOf(current)),
        ))
        for (mode in listOf(false,true)) {
            val rows = moved.rows(mode, moved.pages.keys, old.id)
            assertEquals(current, rows.filterIsInstance<ActivityRow.Thread>().single().thread)
        }
    }

    @Test fun nativeProjectsSharingOneRootKeepSeparateDraftsAndChoices() {
        val keys = listOf("a", "b", null).map { projectDraftKey("host", "wss://example", "/root", it) }
        assertEquals(3, keys.toSet().size)
        assertEquals(keys.last(), projectDraftKey("host", "wss://example", "/root"))
        assertNotEquals(project("a").preferenceId, project("b").preferenceId)
    }
}
