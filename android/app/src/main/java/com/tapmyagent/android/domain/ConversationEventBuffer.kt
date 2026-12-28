package com.tapmyagent.android.domain

// Only discard changes already observed before requesting the page that contains
// the item. A repeated string after the request can be legitimate generated text.
internal class ConversationEventBuffer {
    val events = mutableListOf<ConversationEvent>()
    val readBoundaries = mutableMapOf<ConversationItemKey, Int>()
    var accepting = true

    fun reconcileSnapshot(turns: List<ConversationTurn>) {
        if (events.isEmpty()) return
        val restored = turns.flatMap { it.items }.associateBy { it.key }
        // An in-progress item can be a placeholder. Do not drop text just because
        // the item id exists. Verify the buffered prefix against the returned text.
        val pendingText = mutableMapOf<ConversationItemKey, StringBuilder>()
        events.forEachIndexed { index, event ->
            if (event !is ConversationEvent.ItemChanged || event.method != "item/agentMessage/delta") return@forEachIndexed
            val key = ConversationItemKey(event.turnId, event.itemId)
            if (index >= (readBoundaries[key] ?: 0)) return@forEachIndexed
            val item = restored[key] as? ConversationItem.AgentMessage ?: return@forEachIndexed
            val part = event.update.apply(item.copy(text = "")) as ConversationItem.AgentMessage
            pendingText.getOrPut(key) { StringBuilder() }.append(part.text)
        }
        val confirmedText = pendingText.filter { (key, text) ->
            (restored[key] as ConversationItem.AgentMessage).text.endsWith(text.toString())
        }.keys
        val replay = events.filterIndexed { index, event ->
            when (event) {
                is ConversationEvent.ItemChanged -> {
                    val key = ConversationItemKey(event.turnId, event.itemId)
                    index >= (readBoundaries[key] ?: 0) || key !in restored ||
                        (event.method == "item/agentMessage/delta" && key !in confirmedText)
                }
                is ConversationEvent.ItemUpserted -> !event.isActive || event.item.key !in readBoundaries
                else -> true
            }
        }
        events.clear()
        events.addAll(replay)
    }
}
