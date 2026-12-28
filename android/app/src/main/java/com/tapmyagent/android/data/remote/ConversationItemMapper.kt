package com.tapmyagent.android.data.remote

import com.tapmyagent.android.domain.ActivityKind
import com.tapmyagent.android.domain.ActivityStatus
import com.tapmyagent.android.domain.AgentMessagePhase
import com.tapmyagent.android.domain.AgentMessageDelivery
import com.tapmyagent.android.domain.AsyncUserInputQuestion
import com.tapmyagent.android.domain.AgentTool
import com.tapmyagent.android.domain.AgentState
import com.tapmyagent.android.domain.AgentStatus
import com.tapmyagent.android.domain.SubAgentActivityKind
import com.tapmyagent.android.domain.ChangedFile
import com.tapmyagent.android.domain.ConversationItem
import com.tapmyagent.android.domain.FileChangeKind
import com.tapmyagent.android.domain.UserMessagePart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object ConversationItemMapper {
    fun conversationItem(item: JsonObject, turnId: String): ConversationItem {
        val id = item.requiredString("id")
        return when (val type = item.requiredString("type")) {
            "userMessage" -> ConversationItem.UserMessage(
                id = id,
                turnId = turnId,
                content = item.requiredArray("content").map(::userMessagePart),
                clientId = item.optionalString("clientId"),
            )

            "agentMessage" -> ConversationItem.AgentMessage(
                id = id,
                turnId = turnId,
                text = item.requiredString("text"),
                phase = agentMessagePhase(item.optionalString("phase")),
                delivery = agentMessageDelivery(item.optionalString("delivery")),
                questions = when (val questions = item["questions"]) {
                    null, JsonNull -> emptyList()
                    is JsonArray -> questions.map(::asyncUserInputQuestion)
                    else -> throw ProtocolException("助手消息 questions 必须是数组")
                },
            )

            "reasoning" -> ConversationItem.Reasoning(
                id = id,
                turnId = turnId,
                summaryParts = item.stringArray("summary"),
                rawContentParts = item.stringArray("content"),
            )

            "commandExecution" -> commandExecution(item, id, turnId)

            "fileChange" -> ConversationItem.FileChange(
                id = id,
                turnId = turnId,
                changes = item.requiredArray("changes").map(::changedFile),
                status = activityStatus(item.optionalString("status")),
            )

            "plan" -> ConversationItem.Plan(
                id = id,
                turnId = turnId,
                text = item.requiredString("text"),
            )

            "mcpToolCall" -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.MCP_TOOL,
                title = item.requiredString("tool"),
                summary = item.requiredString("server"),
                details = (item["error"] as? JsonObject)?.optionalString("message").orEmpty(),
                technicalDetails = item.compactText(),
            )

            "dynamicToolCall" -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.DYNAMIC_TOOL,
                title = item.requiredString("tool"),
                summary = item.optionalString("namespace"),
                details = item.dynamicToolOutputText(),
                technicalDetails = JsonObject(item.filterKeys { it != "contentItems" }).compactText(),
            )

            "collabAgentToolCall" -> ConversationItem.AgentCollaboration(
                id = id,
                turnId = turnId,
                tool = agentTool(item.requiredString("tool")),
                status = activityStatus(item.requiredString("status")),
                senderThreadId = item.requiredString("senderThreadId"),
                receiverThreadIds = item.requiredArray("receiverThreadIds").map { it.jsonPrimitive.content },
                prompt = item.optionalString("prompt"),
                model = item.optionalString("model"),
                reasoningEffort = item.optionalString("reasoningEffort"),
                agentsStates = item.requiredObject("agentsStates").mapValues { (_, value) ->
                    val state = value.jsonObject
                    AgentState(
                        status = agentStatus(state.requiredString("status")),
                        message = state.optionalString("message"),
                    )
                },
            )

            "webSearch" -> webSearchActivity(item, turnId)

            "contextCompaction" -> ConversationItem.Activity(
                id = id,
                turnId = turnId,
                kind = ActivityKind.CONTEXT_COMPACTION,
                title = "压缩上下文",
                details = "",
                status = ActivityStatus.COMPLETED,
            )

            "enteredReviewMode", "exitedReviewMode" -> ConversationItem.Activity(
                id = id,
                turnId = turnId,
                kind = ActivityKind.REVIEW,
                title = if (type == "enteredReviewMode") "进入审查" else "完成审查",
                details = item.optionalString("review").orEmpty(),
                status = ActivityStatus.COMPLETED,
            )

            "hookPrompt" -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.HOOK,
                title = "Hook 提示",
                details = item.requiredArray("fragments").joinToString("\n") { fragment ->
                    fragment.jsonObject.requiredString("text")
                },
                technicalDetails = item.compactText(),
            )

            "subAgentActivity" -> ConversationItem.SubAgentActivity(
                id = id,
                turnId = turnId,
                kind = subAgentActivityKind(item.requiredString("kind")),
                agentThreadId = item.requiredString("agentThreadId"),
                agentPath = item.requiredString("agentPath"),
            )

            "imageView" -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.IMAGE_VIEW,
                title = item.requiredString("path").fileName(),
                details = item.requiredString("path"),
                remotePath = item.requiredString("path"),
            )

            "imageGeneration" -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.IMAGE_GENERATION,
                title = "生成图片",
                summary = item.optionalString("revisedPrompt"),
                details = item.optionalString("savedPath").orEmpty(),
                technicalDetails = item.withoutLargeImageResult(),
                remotePath = item.optionalString("savedPath"),
                status = imageGenerationStatus(item.requiredString("status")),
            )

            "sleep" -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.WAIT,
                title = formatDurationMillis(item.requiredLong("durationMs")),
            )

            else -> genericActivity(
                item = item,
                turnId = turnId,
                kind = ActivityKind.UNKNOWN,
                title = "未知活动",
                summary = "客户端尚未支持此类活动",
                technicalDetails = item.compactText(),
            )
        }
    }

    private fun commandExecution(item: JsonObject, id: String, turnId: String): ConversationItem {
        val command = item.requiredString("command")
        val cwd = item.requiredString("cwd")
        val output = item.optionalString("aggregatedOutput").orEmpty()
        val exitCode = item["exitCode"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.intOrNull
        val status = activityStatus(item.optionalString("status"))
        return when (item.optionalString("source") ?: "agent") {
            "userShell" -> ConversationItem.UserShellCommand(
                id = id,
                turnId = turnId,
                command = command,
                cwd = cwd,
                output = output,
                exitCode = exitCode,
                durationMillis = item.optionalLong("durationMs"),
                status = status,
            )

            "agent", "unifiedExecStartup", "unifiedExecInteraction" -> ConversationItem.CommandExecution(
                id = id,
                turnId = turnId,
                command = command,
                cwd = cwd,
                output = output,
                exitCode = exitCode,
                status = status,
                processId = item.optionalString("processId"),
            )

            else -> throw ProtocolException("未知命令执行来源：${item.optionalString("source")}")
        }
    }

    private fun genericActivity(
        item: JsonObject,
        turnId: String,
        kind: ActivityKind,
        title: String,
        summary: String? = null,
        details: String = "",
        technicalDetails: String? = null,
        remotePath: String? = null,
        status: ActivityStatus = activityStatus(item.optionalString("status")),
    ) = ConversationItem.Activity(
        id = item.requiredString("id"),
        turnId = turnId,
        kind = kind,
        title = title,
        summary = summary,
        details = details,
        technicalDetails = technicalDetails,
        remotePath = remotePath,
        status = status,
    )

    private fun userMessagePart(input: JsonElement): UserMessagePart {
        val value = input.jsonObject
        return when (value.requiredString("type")) {
            "text" -> UserMessagePart.Text(value.requiredString("text"))
            "image" -> {
                val url = value.optionalString("url")
                val fileId = value.optionalString("fileId")
                if (url == null && fileId == null) throw ProtocolException("图片缺少 url 或 fileId")
                UserMessagePart.Image(url = url, fileId = fileId)
            }
            "localImage" -> UserMessagePart.LocalImage(value.requiredString("path"))
            "audio" -> UserMessagePart.Audio(value.requiredString("url"))
            "localAudio" -> UserMessagePart.LocalAudio(value.requiredString("path"))
            "skill" -> UserMessagePart.Skill(value.requiredString("name"), value.requiredString("path"))
            "mention" -> UserMessagePart.Mention(value.requiredString("name"), value.requiredString("path"))
            else -> throw ProtocolException("未知用户输入类型：${value.requiredString("type")}")
        }
    }

    private fun changedFile(element: JsonElement): ChangedFile {
        val value = element.jsonObject
        val kindValue = value.requiredObject("kind")
        val kind = when (val type = kindValue.requiredString("type")) {
            "add" -> FileChangeKind.Add
            "delete" -> FileChangeKind.Delete
            "update" -> FileChangeKind.Update(movePath = kindValue.optionalString("move_path"))
            else -> throw ProtocolException("未知文件修改类型：$type")
        }
        return ChangedFile(
            path = value.requiredString("path"),
            kind = kind,
            diff = value.requiredString("diff"),
        )
    }

    private fun activityStatus(value: String?): ActivityStatus = when (value) {
        "inProgress" -> ActivityStatus.IN_PROGRESS
        "completed" -> ActivityStatus.COMPLETED
        "interrupted" -> ActivityStatus.INTERRUPTED
        "failed" -> ActivityStatus.FAILED
        "declined" -> ActivityStatus.DECLINED
        null -> ActivityStatus.COMPLETED
        else -> throw ProtocolException("未知活动状态：$value")
    }

    private fun agentMessagePhase(value: String?): AgentMessagePhase? = when (value) {
        null -> null
        "commentary" -> AgentMessagePhase.COMMENTARY
        "final_answer" -> AgentMessagePhase.FINAL_ANSWER
        else -> throw ProtocolException("未知助手消息阶段：$value")
    }

    private fun agentMessageDelivery(value: String?): AgentMessageDelivery? = when (value) {
        null -> null
        "async" -> AgentMessageDelivery.ASYNC
        else -> throw ProtocolException("未知助手消息投递方式：$value")
    }

    private fun asyncUserInputQuestion(element: JsonElement): AsyncUserInputQuestion {
        val value = element as? JsonObject ?: throw ProtocolException("异步问题必须是对象")
        val options = when (val options = value["options"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> options.map { option ->
                val text = option as? JsonPrimitive
                if (text?.isString != true) throw ProtocolException("异步问题选项必须是字符串")
                text.content
            }
            else -> throw ProtocolException("异步问题 options 必须是数组")
        }
        return AsyncUserInputQuestion(title = value.requiredString("title"), options = options)
    }

    private fun imageGenerationStatus(value: String): ActivityStatus = when (value) {
        "in_progress" -> ActivityStatus.IN_PROGRESS
        "completed" -> ActivityStatus.COMPLETED
        "failed" -> ActivityStatus.FAILED
        else -> throw ProtocolException("未知图片生成状态：$value")
    }

    private fun agentTool(tool: String): AgentTool = when (tool) {
        "spawnAgent" -> AgentTool.SPAWN
        "sendInput" -> AgentTool.SEND_INPUT
        "resumeAgent" -> AgentTool.RESUME
        "wait" -> AgentTool.WAIT
        "closeAgent" -> AgentTool.CLOSE
        "sendMessage" -> AgentTool.SEND_MESSAGE
        "followupTask" -> AgentTool.FOLLOWUP_TASK
        "interruptAgent" -> AgentTool.INTERRUPT
        "listAgents" -> AgentTool.LIST
        else -> throw ProtocolException("未知协作代理操作：$tool")
    }

    private fun agentStatus(status: String): AgentStatus = when (status) {
        "pendingInit" -> AgentStatus.PENDING_INIT
        "running" -> AgentStatus.RUNNING
        "interrupted" -> AgentStatus.INTERRUPTED
        "completed" -> AgentStatus.COMPLETED
        "errored" -> AgentStatus.ERRORED
        "shutdown" -> AgentStatus.SHUTDOWN
        "notFound" -> AgentStatus.NOT_FOUND
        else -> throw ProtocolException("未知子代理状态：$status")
    }

    private fun subAgentActivityKind(kind: String): SubAgentActivityKind = when (kind) {
        "started" -> SubAgentActivityKind.STARTED
        "interacted" -> SubAgentActivityKind.INTERACTED
        "interrupted" -> SubAgentActivityKind.INTERRUPTED
        "completed" -> SubAgentActivityKind.COMPLETED
        else -> throw ProtocolException("未知子代理活动：$kind")
    }

    private fun webSearchActivity(item: JsonObject, turnId: String): ConversationItem.Activity {
        val query = item.requiredString("query").takeIf(String::isNotBlank)
        val action = item.optionalObject("action")
        val title: String
        val summary: String?
        val details: String
        when (val type = action?.requiredString("type")) {
            "search" -> {
                val queries = (listOfNotNull(action.optionalString("query")) +
                    action["queries"].optionalArray("queries").map { it.jsonPrimitive.content })
                    .filter(String::isNotBlank)
                    .distinct()
                // action 的搜索词是完整参数，顶层 query 仅是服务端生成的操作摘要
                val searchTerms = queries.ifEmpty { listOfNotNull(query) }
                title = if (searchTerms.size > 1) "搜索网页 · ${searchTerms.size} 个关键词" else "搜索网页"
                summary = searchTerms.firstOrNull()
                details = when (searchTerms.size) {
                    0 -> ""
                    1 -> "搜索词\n${searchTerms.single()}"
                    else -> "搜索词\n" + searchTerms.mapIndexed { index, term -> "${index + 1}. $term" }
                        .joinToString("\n\n")
                }
            }
            "openPage" -> {
                val url = action.optionalString("url")?.takeIf(String::isNotBlank)
                title = "打开网页"
                summary = url
                details = url?.let { "网址\n$it" }.orEmpty()
            }
            "findInPage" -> {
                val url = action.optionalString("url")?.takeIf(String::isNotBlank)
                val pattern = action.optionalString("pattern")?.takeIf(String::isNotBlank)
                title = "页内查找"
                summary = pattern
                details = listOfNotNull(
                    pattern?.let { "查找内容\n$it" },
                    url?.let { "网址\n$it" },
                ).joinToString("\n\n")
            }
            null, "other" -> {
                title = "网页搜索"
                summary = query
                details = query?.let { "操作内容\n$it" }.orEmpty()
            }
            else -> throw ProtocolException("未知网页搜索操作：$type")
        }
        return genericActivity(
            item = item,
            turnId = turnId,
            kind = ActivityKind.WEB_SEARCH,
            title = title,
            summary = summary,
            details = listOf(details, webSearchResultsText(item))
                .filter(String::isNotBlank)
                .joinToString("\n\n"),
        )
    }

    private fun webSearchResultsText(item: JsonObject): String {
        // results 由协议定义为开放 JSON，仅展示已知文本结果，不把未知元数据转成正文
        val results = item["results"].optionalArray("results").mapNotNull { value ->
            val result = value as? JsonObject ?: return@mapNotNull null
            if (result.optionalString("type") != "text_result") return@mapNotNull null
            listOfNotNull(
                result.optionalString("title"),
                result.optionalString("url"),
                result.optionalString("snippet"),
            ).filter(String::isNotBlank).joinToString("\n").takeIf(String::isNotBlank)
        }
        return if (results.isEmpty()) "" else "搜索结果\n${results.joinToString("\n\n")}"
    }

    private fun JsonObject.dynamicToolOutputText(): String = (this["contentItems"] as? JsonArray).orEmpty()
        .map { it.jsonObject }
        .joinToString("\n") { content ->
            when (content.requiredString("type")) {
                "inputText" -> content.requiredString("text")
                "inputImage" -> "[图片]"
                "inputAudio" -> "[音频]"
                else -> throw ProtocolException("未知动态工具输出类型：${content.requiredString("type")}")
            }
        }

    private fun JsonObject.withoutLargeImageResult(): String = JsonObject(
        filterKeys { it != "result" },
    ).compactText()

    private fun String.fileName(): String = substringAfterLast('/').ifBlank { this }

    private fun formatDurationMillis(durationMillis: Long): String = when {
        durationMillis < 1_000 -> "$durationMillis 毫秒"
        durationMillis < 60_000 -> "${durationMillis / 1_000} 秒"
        else -> "${durationMillis / 60_000} 分钟"
    }
}

private fun JsonObject.stringArray(name: String): List<String> =
    if (containsKey(name)) requiredArray(name).map { it.jsonPrimitive.content } else emptyList()
