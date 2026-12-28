package com.tapmyagent.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tapmyagent.android.data.local.TaskPreferences
import com.tapmyagent.android.domain.ConversationNotification
import com.tapmyagent.android.domain.ThreadAttention

data class ConversationTarget(val serverId: String, val threadId: String, val focusRequest: Boolean = false)

internal enum class TaskAlert(val id: String, val label: String, val urgent: Boolean = true) {
    APPROVAL("tapmyagent_approval", "等待审批"),
    INPUT("tapmyagent_input", "等待回复"),
    FAILED("tapmyagent_failed", "执行失败"),
    RESULT("tapmyagent_results", "任务完成", false),
}

internal fun ConversationNotification.alertType() = when {
    approval -> TaskAlert.APPROVAL
    attention == ThreadAttention.NEEDS_INPUT -> TaskAlert.INPUT
    attention == ThreadAttention.FAILED -> TaskAlert.FAILED
    else -> TaskAlert.RESULT
}

class ConversationNotificationController(private val context: Context) {
    @Volatile
    private var appInForeground = true

    private val preferences = TaskPreferences(context)
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        TaskAlert.entries.forEach { alert ->
            val importance = if (alert.urgent) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT
            manager.createNotificationChannel(NotificationChannel(alert.id, alert.label, importance).apply {
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            })
        }
    }

    fun setAppInForeground(value: Boolean) {
        appInForeground = value
    }

    fun notify(event: ConversationNotification) {
        if (appInForeground || !canPostNotifications()) return
        if (preferences.muted(event.serverId) || preferences.muted(event.serverId, event.threadId)) return
        val alert = event.alertType()
        val notificationTag = alert.id + ":" + event.serverId + ":" + event.threadId
        val notificationId = notificationTag.hashCode()
        val intent = Intent(context, MainActivity::class.java).apply {
            action = notificationTag
            putExtra(EXTRA_FOCUS_REQUEST, event.attention == ThreadAttention.NEEDS_INPUT)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_SERVER_ID, event.serverId)
            putExtra(EXTRA_THREAD_ID, event.threadId)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hidden = NotificationCompat.Builder(context, alert.id)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText("打开应用查看任务")
            .build()
        val notification = NotificationCompat.Builder(context, alert.id)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(event.title)
            .setContentText(event.message)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!alert.urgent)
            .setPriority(
                if (event.attention == ThreadAttention.NEEDS_INPUT || event.attention == ThreadAttention.FAILED) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_DEFAULT
                },
            )
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationTag, notificationId, notification)
        } catch (_: SecurityException) {
            // Permission can be revoked between the explicit check and this call
        }
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val EXTRA_SERVER_ID = "conversation_server_id"
        const val EXTRA_THREAD_ID = "conversation_thread_id"
        const val EXTRA_FOCUS_REQUEST = "conversation_focus_request"
    }
}
