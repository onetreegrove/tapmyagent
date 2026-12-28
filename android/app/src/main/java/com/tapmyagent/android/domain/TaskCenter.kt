package com.tapmyagent.android.domain

internal suspend fun collectTaskPages(load: suspend (String?) -> String?) {
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    do {
        cursor = load(cursor)
        check(cursor == null || seen.add(cursor)) { "任务列表返回了重复的游标" }
    } while (cursor != null)
}

internal enum class TaskGroup(val label: String) {
    APPROVAL("等待审批"), INPUT("等待回复"), FAILED("执行失败"), RUNNING("运行中"), READY("已完成待查看"), PINNED("其他置顶会话"),
}

internal fun ThreadSummary.taskGroup(attention: ThreadAttention?): TaskGroup? = when {
    ThreadActiveFlag.WAITING_APPROVAL in activeFlags -> TaskGroup.APPROVAL
    ThreadActiveFlag.WAITING_INPUT in activeFlags || attention == ThreadAttention.NEEDS_INPUT -> TaskGroup.INPUT
    status == ThreadRuntimeStatus.SYSTEM_ERROR -> TaskGroup.FAILED
    status == ThreadRuntimeStatus.ACTIVE -> TaskGroup.RUNNING
    attention == ThreadAttention.FAILED -> TaskGroup.FAILED
    attention == ThreadAttention.READY -> TaskGroup.READY
    else -> null
}

internal fun taskGroups(
    threads: List<ThreadSummary>, attention: Map<String, ThreadAttentionState>, pins: Set<String> = emptySet(),
) =
    threads.distinctBy { it.id }.sortedWith(compareByDescending<ThreadSummary> { it.id in pins }
        .thenByDescending { it.recencyAt ?: it.updatedAt })
        .mapNotNull { thread ->
            val group = thread.taskGroup(attention[thread.id]?.attention) ?: TaskGroup.PINNED.takeIf { thread.id in pins }
            group?.let { it to thread }
        }
        .groupBy({ it.first }, { it.second }).toSortedMap()


internal fun diagnosticHint(error: UserFacingError): String {
    val cause = (error.summary + " " + error.technicalDetails.orEmpty()).lowercase()
    return when {
        listOf("certificate", "certpath", "ssl", "tls", "证书", "安全连接").any(cause::contains) ->
            "请核对设备时间、共享地址与证书有效期。"
        listOf("401", "403", "unauthorized", "forbidden", "token", "认证").any(cause::contains) ->
            "请核对端口和该共享服务的令牌。"
        listOf("unknownhost", "找不到服务器", "resolve host").any(cause::contains) ->
            "请检查主机名、DNS 与 VPN 连接。"
        listOf("timeout", "timed out", "超时", "unreachable").any(cause::contains) ->
            "请确认 VPN 路由可达、主机已唤醒并允许本地网络访问。"
        listOf("refused", "econnrefused").any(cause::contains) ->
            "请检查 Mac 共享服务是否启动，端口是否正确。"
        else -> "请检查网络、共享服务和服务器地址，再尝试重新连接。"
    }
}

internal class TaskObservation {
    private val starts = mutableMapOf<String, Pair<TaskGroup, Long>>()

    fun update(groups: Map<TaskGroup, List<ThreadSummary>>, now: Long): Map<String, Long> {
        val result = mutableMapOf<String, Long>()
        groups.forEach { (group, threads) ->
            if (group == TaskGroup.RUNNING || group == TaskGroup.APPROVAL || group == TaskGroup.INPUT) {
                threads.forEach { thread ->
                    val since = starts[thread.id]?.takeIf { it.first == group }?.second ?: now
                    starts[thread.id] = group to since
                    result[thread.id] = (now - since).coerceAtLeast(0L) / 60_000L
                }
            }
        }
        starts.keys.retainAll(result.keys)
        return result
    }
}

internal fun resolvedWatch(turnId: String, turns: List<ConversationTurn>): ConversationTurnStatus? =
    turns.firstOrNull { it.id == turnId }?.status?.takeUnless { it == ConversationTurnStatus.IN_PROGRESS }
