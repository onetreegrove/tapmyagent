package com.tapmyagent.android.data.local

import android.content.Context
import com.tapmyagent.android.domain.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun opaque(value: String) = UUID.nameUUIDFromBytes(value.toByteArray()).toString()

// Names contain no projects or user content. Check the encrypted binding on every read.
internal class ReadingCache(context: Context, private val cipher: CredentialCipher) {
    private val root = File(context.noBackupFilesDir, "reading")
    private val lock = Mutex()
    private fun folder(server: String) = File(root, opaque(server))
    private fun file(server: String, key: String) =
        File(folder(server), key.substringBefore(':') + "-" + opaque(key))

    private suspend fun <T> io(operation: () -> T): T? = withContext(Dispatchers.IO) {
        lock.withLock { runCatching(operation).getOrNull() }
    }

    // Never treat a temporarily unavailable encryption key as an empty queue.
    suspend fun readOutbox(server: String, key: String): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!file(server, key).exists()) null else decrypt(server, key)
        }
    }

    suspend fun read(server: String, key: String): String? = io { decrypt(server, key) }

    private fun decrypt(server: String, key: String): String {
        val file = file(server, key)
        val data = cipher.decrypt(Json.decodeFromString<EncryptedCredential>(file.readText()))
        val prefix = "$server\n$key\n"
        require(data.startsWith(prefix))
        file.setLastModified(System.currentTimeMillis())
        return data.substring(prefix.length)
    }

    suspend fun write(server: String, key: String, data: String): Boolean = io {
        val dest = file(server, key)
        if (data.toByteArray().size > 1_500_000) {
            dest.delete()
            return@io false
        }
        folder(server).mkdirs()
        val tmp = File(folder(server), "writing")
        tmp.writeText(Json.encodeToString(cipher.encrypt("$server\n$key\n$data")))
        check(tmp.renameTo(dest))
        if (key.startsWith("chat:")) folder(server).listFiles().orEmpty()
            .filter { it.name.startsWith("chat-") }.sortedByDescending { it.lastModified() }
            .drop(12).forEach { it.delete() }
        true
    } == true

    suspend fun remove(server: String, thread: String) = io { file(server, "chat:$thread").delete() }
    suspend fun clear(server: String, forget: Boolean = false) = io {
        folder(server).listFiles().orEmpty().filter { forget || !(it.name.startsWith("outbox-") || it.name.startsWith("phrases-") || it.name.startsWith("path-")) }
            .forEach { it.delete() }
    }
}

@Serializable
internal data class ReadingTranscript(
    val title: String, val cwd: String, val turns: List<Turn>,
) {
    @Serializable data class Turn(val id: String, val status: ConversationTurnStatus, val messages: List<Message>)
    @Serializable data class Message(val id: String, val user: Boolean, val text: String)

    fun restore(server: String, name: String, thread: String) =
        ConversationState(server, name, thread, title, cwd, ConversationHistory(turns.map { turn ->
            ConversationTurn(turn.id, turn.status, turn.messages.map {
                if (it.user) ConversationItem.UserMessage(it.id, turn.id, listOf(UserMessagePart.Text(it.text)))
                else ConversationItem.AgentMessage(it.id, turn.id, it.text)
            })
        }), needsSync = true, canAcceptDirectInput = false)

    companion object {
        fun capture(value: ConversationState): ReadingTranscript {
            var room = 320_000
            val turns = value.history.turns.takeLast(60).asReversed().mapNotNull { turn ->
                val messages = turn.items.asReversed().mapNotNull messages@{ item ->
                    if (item is ConversationItem.AgentMessage && item.phase == AgentMessagePhase.COMMENTARY && !item.isAsyncQuestion)
                        return@messages null
                    val text = item.publicText() ?: return@messages null
                    if (room <= 0) return@messages null
                    val saved = if (text.length > room) "… " + text.takeLast(room) else text
                    room -= saved.length
                    Message(item.id, item is ConversationItem.UserMessage, saved)
                }.asReversed()
                if (messages.isEmpty()) null else Turn(turn.id, turn.status, messages)
            }.asReversed()
            return ReadingTranscript(value.title, value.cwd, turns)
        }
    }
}
