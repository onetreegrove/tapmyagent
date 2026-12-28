package com.tapmyagent.android.domain

import kotlinx.coroutines.flow.Flow

data class DraftFailure(
    val key: DraftKey,
    val error: Throwable,
)

interface DraftRepository {
    val summaries: Flow<List<DraftSummary>>
    val saving: Flow<Set<DraftKey>> get() = kotlinx.coroutines.flow.flowOf(emptySet())
    val failures: Flow<DraftFailure>

    suspend fun load(key: DraftKey): ConversationDraft?

    fun schedule(draft: ConversationDraft)

    fun flush(key: DraftKey)

    suspend fun save(draft: ConversationDraft)

    suspend fun delete(key: DraftKey)

    suspend fun deleteIfRevision(key: DraftKey, revision: String)

    suspend fun deleteServer(serverId: String)

    suspend fun renameThread(serverId: String, threadId: String, title: String)
}
