@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.layout.size
import com.tapmyagent.android.domain.ActivityStatus
import com.tapmyagent.android.domain.AgentMessagePhase
import com.tapmyagent.android.domain.ConversationItem

internal enum class ActivityGroupMetricType {
    REASONING,
    PROGRESS,
    COMMAND,
    FILE,
    AGENT,
    ACTIVITY,
}

internal data class ActivityGroupMetric(
    val type: ActivityGroupMetricType,
    val count: Int,
    val failedCount: Int = 0,
)

internal fun activityGroupMetrics(items: List<ConversationItem>): List<ActivityGroupMetric> {
    val reasoningCount = items.count { it is ConversationItem.Reasoning }
    val progressCount = items.count {
        it is ConversationItem.Plan ||
            it is ConversationItem.AgentMessage && it.phase == AgentMessagePhase.COMMENTARY
    }
    val commands = items.filterIsInstance<ConversationItem.CommandExecution>()
    val fileChanges = items.filterIsInstance<ConversationItem.FileChange>()
    val activities = items.filterIsInstance<ConversationItem.Activity>()
    val agentItems = items.filter {
        it is ConversationItem.AgentCollaboration || it is ConversationItem.SubAgentActivity
    }
    return buildList {
        if (reasoningCount > 0) add(ActivityGroupMetric(ActivityGroupMetricType.REASONING, reasoningCount))
        if (progressCount > 0) add(ActivityGroupMetric(ActivityGroupMetricType.PROGRESS, progressCount))
        if (commands.isNotEmpty()) {
            add(
                ActivityGroupMetric(
                    type = ActivityGroupMetricType.COMMAND,
                    count = commands.size,
                    failedCount = commands.count { it.status == ActivityStatus.FAILED },
                ),
            )
        }
        if (fileChanges.isNotEmpty()) {
            add(
                ActivityGroupMetric(
                    type = ActivityGroupMetricType.FILE,
                    count = fileChanges.size,
                    failedCount = fileChanges.count { it.status == ActivityStatus.FAILED },
                ),
            )
        }
        if (agentItems.isNotEmpty()) {
            add(
                ActivityGroupMetric(
                    type = ActivityGroupMetricType.AGENT,
                    count = agentItems.size,
                    failedCount = agentItems.count { it.activityStatus() == ActivityStatus.FAILED },
                ),
            )
        }
        if (activities.isNotEmpty()) {
            add(
                ActivityGroupMetric(
                    type = ActivityGroupMetricType.ACTIVITY,
                    count = activities.size,
                    failedCount = activities.count { it.status == ActivityStatus.FAILED },
                ),
            )
        }
    }
}
