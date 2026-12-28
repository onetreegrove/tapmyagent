package com.tapmyagent.android.ui.screens.home

import com.tapmyagent.android.domain.ActivityGroup
import com.tapmyagent.android.domain.ActivityPage
import com.tapmyagent.android.domain.ActivityTime
import com.tapmyagent.android.domain.ActivityWindow
import com.tapmyagent.android.domain.ThreadSummary
import com.tapmyagent.android.domain.effectiveRecency

data class GroupChoices(
    val time: Map<String, Boolean> = emptyMap(),
    val projects: Map<String, Boolean> = emptyMap(),
) {
    fun forView(byProject: Boolean) = if (byProject) projects else time

    fun choose(byProject: Boolean, groups: List<ActivityGroup>, open: Boolean): GroupChoices {
        val overrides = forView(byProject) + groups.associate { it.preferenceId to open }
        return if (byProject) copy(projects = overrides) else copy(time = overrides)
    }
}

internal fun HomeUiState.chooseGroups(groups: List<ActivityGroup>, open: Boolean): HomeUiState =
    if (filter.isRecent) copy(choices = choices.choose(byProject, groups, open))
    else copy(filterChoices = filterChoices.choose(byProject, groups, open))

internal fun ThreadSummary.groupKey(byProject: Boolean) = if (byProject) projectKey else timeKey

internal fun ThreadFeed.refreshed(catalog: ActivityPage, calendar: ActivityWindow): ThreadFeed {
    val nonEmpty = (catalog.projects + catalog.times).filter { it.count > 0 }.mapTo(mutableSetOf()) { it.key }
    // Retain requested depth, but only show rows confirmed by the new snapshot.
    val retained = if (window == calendar) pages.filterKeys { it in nonEmpty } else emptyMap()
    return ThreadFeed(
        threads = catalog.data, projects = catalog.projects, times = catalog.times,
        focus = catalog.focus, missingDraftIds = catalog.missingDraftIds, window = calendar,
        snapshotId = catalog.snapshotId,
        pages = retained.mapValues { (key, page) ->
            if (snapshotId != null && snapshotId == catalog.snapshotId)
                return@mapValues page.copy(loading = false)
            val confirmed = catalog.data.filter { it.projectKey == key || it.timeKey == key }
            GroupFeed(confirmed.take(page.threads.size), stale = true, targetSize = page.targetSize)
        },
    )
}

internal sealed class ActivityRow(val key: String) {
    class Header(val group: ActivityGroup) : ActivityRow("group:" + group.key)
    class Thread(val thread: ThreadSummary) : ActivityRow("thread:" + thread.id)
    class More(val group: ActivityGroup, val page: GroupFeed?, val remaining: Int) :
        ActivityRow("more:" + group.key)
}

// A selected thread can be outside this group's page. Keep its cursor intact.
private fun List<ThreadSummary>.including(focus: ThreadSummary?): List<ThreadSummary> =
    if (focus == null || any { it.id == focus.id }) this
    else (this + focus).sortedByDescending { it.effectiveRecency() }

internal fun ThreadFeed.rows(
    byProject: Boolean, expanded: Set<String>, selected: String?,
): List<ActivityRow> = buildList {
    val focus = find(selected)
    // Both views cache pages. A thread may have moved since an older page was read.
    val owners = buildMap<String, String?> {
        pages.values.filterNot(GroupFeed::stale).forEach { page ->
            page.threads.forEach { put(it.id, it.groupKey(byProject)) }
        }
        threads.forEach { put(it.id, it.groupKey(byProject)) }
        focus?.let { put(it.id, it.groupKey(byProject)) }
    }
    val shown = mutableSetOf<String>()
    for (group in groups(byProject)) {
        add(ActivityRow.Header(group))
        if (group.key !in expanded) continue
        val page = pages[group.key]
        val rows = page?.threads.orEmpty()
            .filter { owners[it.id] == null || owners[it.id] == group.key }
            .including(focus?.takeIf { it.groupKey(byProject) == group.key })
            .filter { shown.add(it.id) }
        rows.forEach { add(ActivityRow.Thread(it)) }
        val remaining = (group.count - rows.size).coerceAtLeast(0)
        if (group.count == 0 || page == null || page.loading || page.failed ||
            (page.nextCursor != null && remaining > 0)) {
            add(ActivityRow.More(group, page, remaining))
        }
    }
}
