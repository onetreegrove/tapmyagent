package com.tapmyagent.android.domain

import com.tapmyagent.android.BuildConfig

internal fun validateMacEndpoint(value: String): String {
    val endpoint = validateWebSocketEndpoint(value).trimEnd('/')
    val uri = java.net.URI(endpoint)
    require(uri.scheme == "wss" && uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.port == BuildConfig.MAC_PORT) {
        "请填写 Mac 配对地址，例如 ${BuildConfig.MAC_ENDPOINT}"
    }
    return endpoint
}

internal fun validatePairingCode(value: String) = value.trim().also {
    require(it.matches(Regex("[0-9a-f]{32}"))) { "请填写 32 位一次性配对码" }
}

data class DesktopCatalog(val online: Boolean, val projects: List<DesktopProject>, val continuation: Boolean = false)
data class DesktopProject(val path: String, val name: String, val folders: List<String>, val threads: List<ThreadSummary>)
