package com.tapmyagent.android.domain

/** Tests and saves must resolve exactly the same endpoint, credential and verified key. */
internal class ProxyDraft(
    private val configuration: ProxyConfiguration,
    private val credential: String?,
    private val clearCredential: Boolean,
    private val confirmedKey: SshHostKeyRecord?,
) {
    class Prepared(val profile: ProxyProfile, val credential: String?, val reuseCredential: Boolean)

    fun prepare(current: ProxyProfile?): Prepared {
        val target = validateProxyConfiguration(configuration)
        val reusable = !clearCredential && current?.credentialConfigured == true &&
            current.configuration.hasSameCredentialPurpose(target)
        val supplied = validateProxyCredential(target, credential, reusable)
        val profile = ProxyProfile(
            id = current?.id ?: "preview",
            name = current?.name ?: "测试代理",
            version = current?.version ?: 1,
            configuration = target,
            credentialConfigured = supplied != null || reusable,
            sshHostKey = confirmedKey?.takeIf {
                target is ProxyConfiguration.Ssh && target.host == it.host && target.port == it.port
            },
        )
        return Prepared(profile, supplied, reusable && supplied == null)
    }
}

private fun validateProxyCredential(
    configuration: ProxyConfiguration,
    credential: String?,
    existingCredentialCanBeReused: Boolean,
): String? {
    val acceptsCredential = configuration.requiresCredential() ||
        configuration is ProxyConfiguration.Ssh && configuration.authentication == SshAuthentication.PRIVATE_KEY
    if (!acceptsCredential) return null
    val value = credential?.takeIf(String::isNotEmpty)
    require(!configuration.requiresCredential() || value != null || existingCredentialCanBeReused) {
        "当前认证方式需要凭据"
    }
    value?.let {
        require(!it.contains('\r') && !it.contains('\n')) { "代理凭据不能换行" }
        when (configuration) {
            is ProxyConfiguration.HttpConnect -> {
                if (configuration.authentication == HttpProxyAuthentication.BEARER) {
                    require(it.all { character -> character.code in 0x21..0x7e }) { "代理令牌包含无效字符" }
                }
                require(it.toByteArray().size <= 8 * 1024) { "代理凭据过长" }
            }
            is ProxyConfiguration.Socks5 -> require(it.toByteArray().size <= 255) { "SOCKS5 密码过长" }
            is ProxyConfiguration.Ssh -> require(it.toByteArray().size <= 8 * 1024) { "SSH 凭据过长" }
        }
    }
    return value
}

private fun ProxyConfiguration.hasSameCredentialPurpose(other: ProxyConfiguration): Boolean = when {
    this is ProxyConfiguration.HttpConnect && other is ProxyConfiguration.HttpConnect ->
        url == other.url && username == other.username && authentication == other.authentication
    this is ProxyConfiguration.Socks5 && other is ProxyConfiguration.Socks5 ->
        host == other.host && port == other.port && username == other.username && authentication == other.authentication
    this is ProxyConfiguration.Ssh && other is ProxyConfiguration.Ssh ->
        privateKeyUri == other.privateKeyUri &&
            host == other.host && port == other.port && username == other.username && authentication == other.authentication
    else -> false
}
