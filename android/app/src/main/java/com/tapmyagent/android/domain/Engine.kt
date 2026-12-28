package com.tapmyagent.android.domain

data class EngineCapabilities(
    val desktopProjects: Boolean,
    val runtimeTools: Boolean,
    val modelSelection: Boolean,
    val account: Boolean,
    val newThreads: Boolean,
)

enum class Engine(val label: String, val capabilities: EngineCapabilities) {
    CODEX("Codex", EngineCapabilities(
        desktopProjects = false, runtimeTools = true, modelSelection = true, account = true, newThreads = true,
    )),
    AGY("Antigravity", EngineCapabilities(
        desktopProjects = true, runtimeTools = false, modelSelection = false, account = false, newThreads = false,
    ));

    internal fun supportsRequest(method: String): Boolean = when (this) {
        CODEX -> !method.startsWith("agy/")
        AGY -> method in desktopRequests
    }

    private companion object {
        val desktopRequests = setOf(
            "agy/projects", "agy/continue", "agy/receipt", "thread/list", "thread/loaded/list",
            "thread/resume", "thread/read", "thread/turns/list", "thread/items/list", "thread/unsubscribe",
        )
    }
}
