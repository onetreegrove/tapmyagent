package com.tapmyagent.android.domain

internal enum class ConversationRunStatus {
    ACTIVE,
    SYSTEM_ERROR,
    INACTIVE,
}

internal fun interface ConversationItemUpdate {
    fun apply(item: ConversationItem): ConversationItem
}

internal sealed interface ConversationEvent {
    data class StatusChanged(val status: ConversationRunStatus) : ConversationEvent

    data class NameUpdated(val name: String?) : ConversationEvent

    data class Closed(val notice: ConversationNotice) : ConversationEvent

    data class TokenUsageUpdated(val usage: TokenUsage) : ConversationEvent

    data class GoalChanged(val goal: ThreadGoal?) : ConversationEvent

    data class TurnStarted(val turnId: String) : ConversationEvent

    data class TurnCompleted(
        val turnId: String,
        val status: ConversationTurnStatus,
        val error: UserFacingError?,
    ) : ConversationEvent

    data class PlanUpdated(val plan: ActiveTurnPlan) : ConversationEvent

    data class NoticeAdded(
        val notice: ConversationNotice,
        val terminalError: UserFacingError? = null,
    ) : ConversationEvent

    data class ItemUpserted(
        val item: ConversationItem,
        val isActive: Boolean,
    ) : ConversationEvent

    data class ItemChanged(
        val method: String,
        val turnId: String,
        val itemId: String,
        val markActive: Boolean,
        val update: ConversationItemUpdate,
    ) : ConversationEvent

    data class RequestResolved(val requestKey: String) : ConversationEvent
}

internal fun ConversationState.reduceConversationEvent(
    event: ConversationEvent,
    announceGoal: Boolean = false,
): ConversationState = when (event) {
    is ConversationEvent.StatusChanged -> {
        val active = event.status == ConversationRunStatus.ACTIVE
        copy(
            activeItemKeys = if (active) activeItemKeys else emptySet(),
            isRunning = active,
        )
    }

    is ConversationEvent.NameUpdated -> copy(title = event.name ?: title)
    is ConversationEvent.Closed -> copy(
        activeTurnId = null,
        plan = null,
        pendingRequests = emptyList(),
        canAcceptDirectInput = false,
        activeItemKeys = emptySet(),
        isRunning = false,
        notices = (notices + event.notice).takeLast(MAX_NOTICES),
    )

    is ConversationEvent.TokenUsageUpdated -> copy(
        tokenUsage = event.usage,
        runtimeStatus = runtimeStatus.reduce(RuntimeStatusEvent.TokenUsageSynced),
    )
    is ConversationEvent.GoalChanged -> withGoal(event.goal, announceGoal).copy(
        runtimeStatus = runtimeStatus.reduce(RuntimeStatusEvent.GoalSynced),
    )
    is ConversationEvent.TurnStarted -> if (activeTurnId == event.turnId ||
        history.turns.any { it.id == event.turnId && it.status != ConversationTurnStatus.IN_PROGRESS }
    ) {
        this
    } else copy(
        history = history.copy(
            turns = history.turns.upsertConversationTurn(
                ConversationTurn(event.turnId, ConversationTurnStatus.IN_PROGRESS),
            ),
        ),
        activeItemKeys = emptySet(),
        activeTurnId = event.turnId,
        isRunning = true,
        plan = null,
        errorMessage = null,
    )

    is ConversationEvent.TurnCompleted -> {
        val finished = copy(
            history = history.copy(
                turns = history.turns.upsertConversationTurn(
                    ConversationTurn(event.turnId, event.status, error = event.error),
                ),
            ),
            pendingRequests = pendingRequests.filterNot { it.turnId == event.turnId },
        ).withoutActiveItems(event.turnId)
        if (!isCurrentCompletion(event)) finished else finished.copy(
            activeTurnId = null,
            isRunning = false,
            plan = null,
            errorMessage = event.error,
        )
    }

    is ConversationEvent.PlanUpdated -> withActiveTurnPlan(event.plan)
    is ConversationEvent.NoticeAdded -> copy(
        notices = (notices + event.notice).takeLast(MAX_NOTICES),
        errorMessage = event.terminalError ?: errorMessage,
    )

    is ConversationEvent.ItemUpserted -> withConversationItem(event.item, event.isActive)
    is ConversationEvent.ItemChanged -> withUpdatedConversationItem(
        turnId = event.turnId,
        itemId = event.itemId,
        markActive = event.markActive,
        transform = event.update::apply,
    ) ?: this

    is ConversationEvent.RequestResolved -> copy(
        pendingRequests = pendingRequests.filterNot { it.requestKey == event.requestKey },
    )
}

internal fun ConversationState.isCurrentCompletion(event: ConversationEvent.TurnCompleted): Boolean =
    (activeTurnId == null || activeTurnId == event.turnId) &&
        history.turns.none { it.id == event.turnId && it.status != ConversationTurnStatus.IN_PROGRESS }

internal fun ConversationEvent.TurnCompleted.resultMessage(shell: Boolean, shellFailed: Boolean): String = when {
    status == ConversationTurnStatus.INTERRUPTED -> if (shell) "Shell 命令已中断" else "任务已中断"
    error != null -> error.summary
    shellFailed -> "Shell 命令执行失败，可以查看输出"
    status == ConversationTurnStatus.FAILED -> "任务执行失败，可以查看详情"
    shell -> "Shell 命令已完成，可以查看输出"
    else -> "任务已完成，可以查看结果"
}

private fun List<ConversationTurn>.upsertConversationTurn(turn: ConversationTurn): List<ConversationTurn> {
    val index = indexOfFirst { it.id == turn.id }
    if (index == -1) return this + turn
    return toMutableList().apply {
        val current = get(index)
        set(index, current.copy(status = turn.status, error = turn.error))
    }
}

internal fun ConversationState.afterSubmissionFailure(
    steeredTurnId: String?,
    error: UserFacingError,
): ConversationState = if (steeredTurnId != null || activeTurnId != null) {
    copy(errorMessage = error)
} else {
    copy(isRunning = false, errorMessage = error)
}
