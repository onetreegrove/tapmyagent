package com.hebo.codex.domain
internal fun completedThreadAttention(
    hasError: Boolean,
    isViewed: Boolean,
): ThreadAttention? = if (isViewed) {
    null
} else if (hasError) {
    ThreadAttention.FAILED
} else {
    ThreadAttention.READY
}
internal fun availableInputResources(
    skills: List<FeatureEntry>,
    apps: List<FeatureEntry>,
    plugins: List<FeatureEntry>,
): List<FeatureEntry> =
    skills.filter { entry -> entry.enabled != false } +
        apps.filter { entry -> entry.enabled != false && entry.metadata["accessible"] == "true" } +
        plugins.filter { entry -> entry.installed == true && entry.enabled != false }
