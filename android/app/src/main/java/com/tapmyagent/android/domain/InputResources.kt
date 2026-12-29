package com.tapmyagent.android.domain

import com.tapmyagent.android.data.remote.StableFeatureApi
import com.tapmyagent.android.util.runSuspendCatching
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal data class InputResourceLoadResult(
    val entries: List<FeatureEntry> = emptyList(),
    val failed: Set<FeatureArea> = emptySet(),
)

// Mention completion must never enumerate the marketplace. Its response can exceed
// the transport frame limit and close the shared conversation connection.
internal suspend fun StableFeatureApi.inputResources(
    trigger: Char,
    cwd: String?,
    threadId: String? = null,
    capabilities: EngineCapabilities,
): InputResourceLoadResult = coroutineScope {
    val sources = when (trigger) {
        '@' -> listOf(FeatureArea.APPS, FeatureArea.PLUGINS)
        '$' -> listOf(FeatureArea.SKILLS)
        else -> return@coroutineScope InputResourceLoadResult()
    }
    val results = sources.filter {
        when (it) {
            FeatureArea.APPS -> capabilities.apps
            FeatureArea.PLUGINS -> capabilities.plugins
            FeatureArea.SKILLS -> capabilities.skills
            else -> false
        }
    }.associateWith { source ->
        async {
            runSuspendCatching {
                when (source) {
                    FeatureArea.APPS -> installedApps(threadId)
                    FeatureArea.PLUGINS -> installedPlugins(cwd).entries
                    FeatureArea.SKILLS -> catalog(source, cwd).entries
                    else -> error("Unsupported input source")
                }
            }
        }
    }.mapValues { it.value.await() }
    fun entries(source: FeatureArea) = results[source]?.getOrNull().orEmpty()
    InputResourceLoadResult(
        entries = availableInputResources(
            skills = entries(FeatureArea.SKILLS),
            apps = entries(FeatureArea.APPS),
            plugins = entries(FeatureArea.PLUGINS),
        ).distinctBy { it.kind to it.id },
        failed = results.filterValues { it.isFailure }.keys,
    )
}

internal fun availableInputResources(
    skills: List<FeatureEntry>,
    apps: List<FeatureEntry>,
    plugins: List<FeatureEntry>,
): List<FeatureEntry> =
    skills.filter { entry -> entry.kind == FeatureKind.SKILL && entry.enabled != false } +
        apps.filter { entry -> entry.kind == FeatureKind.APP && entry.enabled != false && entry.metadata["accessible"] == "true" } +
        plugins.filter { entry -> entry.kind == FeatureKind.PLUGIN && entry.installed == true && entry.enabled != false }
