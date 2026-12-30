package com.tapmyagent.android.data.local

import com.tapmyagent.android.domain.ConversationDraft
import com.tapmyagent.android.domain.DraftAttachment
import com.tapmyagent.android.domain.ThreadOptions
import com.tapmyagent.android.domain.projectDraftKey
import com.tapmyagent.android.ui.screens.home.loadProjectDraft
import com.tapmyagent.android.domain.TurnOptions
import com.tapmyagent.android.domain.UserInputPart
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomQueuedDraftRepositoryTest {
    @Test
    fun failedCleanupIsRetriedBeforeNextWriteWithoutRemovingReferences() = runTest {
        val root = Files.createTempDirectory("attachment-retry").toFile()
        try {
            val dir = root.resolve("draft_attachments").resolve("a".repeat(64)).apply { mkdirs() }
            val orphan = dir.resolve("orphan").apply { writeText("old") }
            val keep = dir.resolve("keep").apply { writeText("current") }
            assertTrue(!pruneAttachments(dir, setOf("keep")) { false })
            assertTrue(orphan.exists())
            assertTrue(pruneAttachments(dir, setOf("keep")))
            assertTrue(!orphan.exists() && keep.exists())
            val next = RoomDraftRepository(MemoryDraftDao(), root, Json, backgroundScope)
            next.save(queuedDraft(listOf(UserInputPart.Text("next"))))
            assertTrue(!dir.exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun persistsRestoredQueueMessageAndAttachmentsAsOrdinaryDraft() = runTest {
        val directory = Files.createTempDirectory(Path.of("/tmp"), "codex-queued-draft-test-").toFile()
        val dao = MemoryDraftDao()
        val input = listOf(
            UserInputPart.Text("检查 [图片]"),
            UserInputPart.Image("https://example.test/image.png", "original"),
            UserInputPart.UploadedImage("file-1", "high"),
            UserInputPart.LocalImage("/workspace/图片.png", "low"),
            UserInputPart.Audio("https://example.test/audio.wav"),
            UserInputPart.LocalAudio("/workspace/audio.wav"),
            UserInputPart.Skill("review", "/skills/review/SKILL.md"),
            UserInputPart.Mention("README.md", "/workspace/README.md"),
            UserInputPart.Text("保留结尾说明"),
        )
        val draft = queuedDraft(input).copy(inputRevision = "desktop-revision")

        try {
            RoomDraftRepository(dao, directory, Json, backgroundScope).save(draft)
            val restored = RoomDraftRepository(dao, directory, Json, backgroundScope).load(draft.key)

            assertEquals("检查 [图片]\n保留结尾说明", (restored as ConversationDraft.Thread).message)
            assertEquals(input.filterNot { it is UserInputPart.Text }, restored.attachments.map(DraftAttachment::input))
            assertEquals(restored.attachments.size, dao.entities.value.single().attachmentCount)
            assertEquals(draft, restored)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun editingRestoredQueueDraftPersistsOnlyCurrentMessageAndAttachments() = runTest {
        val directory = Files.createTempDirectory(Path.of("/tmp"), "codex-queued-draft-test-").toFile()
        val dao = MemoryDraftDao()
        val draft = queuedDraft(
            listOf(UserInputPart.Text("原始输入"), UserInputPart.UploadedImage("file-1", "high")),
        )
        val replacement = draft.copy(message = "新草稿", attachments = emptyList(), revision = "revision-2")

        try {
            val repository = RoomDraftRepository(dao, directory, Json, backgroundScope)
            repository.save(draft)
            repository.save(replacement)
            repository.deleteIfRevision(draft.key, draft.revision)
            val restored = RoomDraftRepository(dao, directory, Json, backgroundScope).load(draft.key)

            assertEquals(0, dao.entities.value.single().attachmentCount)
            assertEquals(replacement, restored)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun oldNativeDraftCanMoveBeforeItsDebouncedSaveWithoutReappearing() = runTest {
        val directory = Files.createTempDirectory(Path.of("/tmp"), "project-draft-test-").toFile()
        val dao = MemoryDraftDao()
        val endpoint = "wss://example"
        val id = java.util.UUID.nameUUIDFromBytes("wss://example\u0000/first\u0000id1".toByteArray())
        val draft = ConversationDraft.NewTask("server", id.toString(), "initial", "/first", ThreadOptions(),
            listOf(DraftAttachment("file", UserInputPart.LocalImage("/first/picture.png"))), 1L, "a")
        try {
            RoomDraftRepository(dao, directory, Json, backgroundScope).save(draft)
            val repository = RoomDraftRepository(dao, directory, Json, backgroundScope)
            val stable = projectDraftKey("server", endpoint, "/second", "id1")
            assertEquals(draft, repository.loadProjectDraft(stable, endpoint, "id1"))
            assertEquals(null, repository.loadProjectDraft(stable, endpoint, "id2"))
            assertEquals(draft, repository.loadProjectDraft(stable, endpoint, null, draft.draftId))
            val editing = draft.copy(message = "edited", revision = "b")
            repository.schedule(editing)
            val moved = editing.copy(draftId = stable.target.id, cwd = "/second", revision = "c")
            repository.save(moved)
            repository.deleteIfRevision(editing.key, editing.revision)
            val reopened = RoomDraftRepository(dao, directory, Json, backgroundScope)
            assertEquals(null, reopened.load(draft.key))
            assertEquals(moved, reopened.load(stable))
            assertEquals(1, dao.entities.value.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsMalformedDataUrlsAndMediaTypesThatDoNotMatchTheInput() = runTest {
        val directory = Files.createTempDirectory(Path.of("/tmp"), "codex-queued-draft-test-").toFile()
        val dao = MemoryDraftDao()
        val invalidInputs = listOf(
            UserInputPart.Image("data:audio/wav;base64,UklGRg=="),
            UserInputPart.Audio("data:image/png;base64,aW1hZ2U="),
            UserInputPart.Audio("data:audio/wav;base64"),
            UserInputPart.Audio("data:audio/;base64,UklGRg=="),
        )

        try {
            val repository = RoomDraftRepository(dao, directory, Json, backgroundScope)
            invalidInputs.forEach { input ->
                val failure = runCatching { repository.save(queuedDraft(listOf(input))) }.exceptionOrNull()

                assertTrue(failure is IllegalArgumentException)
                assertTrue(dao.entities.value.isEmpty())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun queuedDraft(input: List<UserInputPart>) = ConversationDraft.Thread(
        serverId = "server-1",
        threadId = "thread-1",
        threadTitle = "队列撤回",
        message = input.filterIsInstance<UserInputPart.Text>().joinToString("\n") { it.text },
        cwd = "/workspace",
        options = TurnOptions(),
        attachments = input.mapIndexedNotNull { index, part ->
            if (part is UserInputPart.Text) null else DraftAttachment("queued:$index", part)
        },
        updatedAtMillis = 1_000,
        revision = "revision-1",
    )

    private class MemoryDraftDao : DraftDao {
        val entities = MutableStateFlow<List<DraftEntity>>(emptyList())

        override fun observeAll() = entities

        override suspend fun get(serverId: String, targetType: String, targetId: String): DraftEntity? =
            entities.value.firstOrNull { it.serverId == serverId && it.targetType == targetType && it.targetId == targetId }

        override suspend fun getByServer(serverId: String): List<DraftEntity> =
            entities.value.filter { it.serverId == serverId }

        override suspend fun upsert(entity: DraftEntity) {
            entities.update { current ->
                current.filterNot {
                    it.serverId == entity.serverId && it.targetType == entity.targetType && it.targetId == entity.targetId
                } + entity
            }
        }

        override suspend fun delete(serverId: String, targetType: String, targetId: String) {
            entities.update { current ->
                current.filterNot { it.serverId == serverId && it.targetType == targetType && it.targetId == targetId }
            }
        }

        override suspend fun deleteServer(serverId: String) {
            entities.update { current -> current.filterNot { it.serverId == serverId } }
        }

        override suspend fun renameThread(serverId: String, threadId: String, title: String) {
            entities.update { current ->
                current.map {
                    if (it.serverId == serverId && it.targetType == "thread" && it.targetId == threadId) {
                        it.copy(contextTitle = title)
                    } else {
                        it
                    }
                }
            }
        }
    }
}
