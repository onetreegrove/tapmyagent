package com.tapmyagent.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import com.tapmyagent.android.ui.TapMyAgentApp
import com.tapmyagent.android.ui.theme.TapMyAgentTheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class MainActivity : ComponentActivity() {
    val updates by lazy { AppUpdates(this) }
    private val notificationTargets = Channel<ConversationTarget>(Channel.BUFFERED)
    private val notificationTargetFlow = notificationTargets.receiveAsFlow()
    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) updates.check(false)
        PreviewCrash.showIfPresent(this)
        enableEdgeToEdge()
        if (savedInstanceState == null) intent.conversationTarget()?.let(notificationTargets::trySend)
        val container = (application as TapMyAgentApplication).container
        setContent {
            TapMyAgentTheme {
                TapMyAgentApp(
                    repository = container.repository,
                    draftRepository = container.draftRepository,
                    queueWithdrawalCoordinator = container.queueWithdrawalCoordinator,
                    quickPhraseRepository = container.quickPhraseRepository,
                    notificationTargets = notificationTargetFlow,
                )
            }
        }
        if (savedInstanceState == null) {
            val permissions = buildList {
                if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
            if (permissions.isNotEmpty()) requestPermissions.launch(permissions.toTypedArray())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.conversationTarget()?.let(notificationTargets::trySend)
    }

    override fun onStart() {
        super.onStart()
        (application as TapMyAgentApplication).container.apply {
            notifications.setAppInForeground(true)
            retryOnForeground()
        }
    }

    override fun onStop() {
        (application as TapMyAgentApplication).container.notifications.setAppInForeground(false)
        super.onStop()
    }
}

private fun Intent.conversationTarget(): ConversationTarget? {
    val serverId = getStringExtra(ConversationNotificationController.EXTRA_SERVER_ID) ?: return null
    val threadId = getStringExtra(ConversationNotificationController.EXTRA_THREAD_ID) ?: return null
    return ConversationTarget(serverId, threadId, getBooleanExtra(ConversationNotificationController.EXTRA_FOCUS_REQUEST, false))
}
