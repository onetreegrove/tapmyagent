package com.tapmyagent.android.ui.screens.chat

// The list ends with a spacer after the messages and optional history control.
internal fun chatLiveEdgeIndex(rowCount: Int, hasHistoryPaging: Boolean): Int =
    rowCount + if (hasHistoryPaging) 1 else 0

internal enum class OutputMotion { NONE, ANIMATE, JUMP }

internal fun followMotion(following: Boolean, canAdvance: Boolean, running: Boolean,
                          distance: Int?, maxStep: Int): OutputMotion = when {
    !following || !canAdvance -> OutputMotion.NONE
    running && distance != null && distance in 1..maxStep -> OutputMotion.ANIMATE
    else -> OutputMotion.JUMP
}

internal fun returnMotion(first: Int, target: Int) =
    if (target - first > 8) OutputMotion.JUMP else OutputMotion.ANIMATE

internal fun readingAnchor(rows: List<ConversationRow>, index: Int, offset: Int, paging: Boolean): String? {
    if (rows.isEmpty()) return null
    val position = index - if (paging) 1 else 0
    val key = rows.getOrNull(position.coerceAtLeast(0))?.key ?: return null
    return (if (position < 0) 0 else offset).toString() + ":" + key
}

internal fun findMessage(rows: List<ConversationRow>, target: String?, item: String?, anchor: String?): Int {
    if (target == null) return rows.indexOfFirst { it.key == anchor?.substringAfter(':') }
    return rows.indexOfFirst { it.turnId == target && (item == null || (it as? ConversationRow.Item)?.item?.id == item) }
        .takeIf { it >= 0 } ?: rows.indexOfFirst { it.turnId == target }
}
