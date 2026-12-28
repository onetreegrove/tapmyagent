package com.tapmyagent.android.domain



internal fun validateGatewayRoot(value: String): String {
    val endpoint = validateWebSocketEndpoint(value).trimEnd('/')
    val uri = java.net.URI(endpoint)
    require(uri.scheme == "wss" && uri.rawPath.isNullOrEmpty() && uri.rawQuery == null) {
        "请填写 wss:// 开头的服务器根地址"
    }
    return endpoint
}

internal fun validatePairingCode(value: String) = value.trim().also {
    require(it.matches(Regex("[0-9a-f]{32}"))) { "请填写 32 位一次性配对码" }
}

data class DesktopCatalog(val online: Boolean, val projects: List<DesktopProject>, val continuation: Boolean = false)
data class DesktopProject(val path: String, val name: String, val folders: List<String>, val threads: List<ThreadSummary>)
