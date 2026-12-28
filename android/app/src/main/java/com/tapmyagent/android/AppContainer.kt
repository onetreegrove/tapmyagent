package com.tapmyagent.android

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import com.tapmyagent.android.data.local.TapMyAgentDatabase
import com.tapmyagent.android.data.local.RoomDraftRepository
import com.tapmyagent.android.data.local.QuickPhraseStore
import com.tapmyagent.android.data.local.ServerStore
import com.tapmyagent.android.data.local.CredentialCipher
import com.tapmyagent.android.data.remote.AppServerClientFactory
import com.tapmyagent.android.domain.AgentRepository
import com.tapmyagent.android.domain.DraftRepository
import com.tapmyagent.android.domain.QuickPhraseRepository
import com.tapmyagent.android.domain.QueueWithdrawalCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json

class AppContainer(context: Context) {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
    }
    private val serverStore = ServerStore(
        context = context,
        credentialCipher = CredentialCipher(),
        json = json,
    )
    private val database = Room.databaseBuilder(
        context = context,
        klass = TapMyAgentDatabase::class.java,
        name = "tapmyagent.db",
    ).setDriver(AndroidSQLiteDriver()).build()
    val notifications = ConversationNotificationController(context)
    val draftRepository: DraftRepository = RoomDraftRepository(
        dao = database.draftDao(),
        filesDir = context.filesDir,
        json = json,
        applicationScope = applicationScope,
    )
    val quickPhraseRepository: QuickPhraseRepository = QuickPhraseStore(
        context = context,
        json = json,
    )

    val repository = AgentRepository(
        serverStore = serverStore,
        clientFactory = AppServerClientFactory(json, context.contentResolver),
        applicationScope = applicationScope,
        notifyConversation = notifications::notify,
        receipts = com.tapmyagent.android.data.local.MessageReceipts(context),
    )
    private val recovery = NetworkRecovery(context, repository, applicationScope)
    fun retryOnForeground() = recovery.wake()

    val queueWithdrawalCoordinator = QueueWithdrawalCoordinator(
        applicationScope = applicationScope,
        draftRepository = draftRepository,
        deleteQueuedInput = repository::deleteQueuedInput,
    )
}
