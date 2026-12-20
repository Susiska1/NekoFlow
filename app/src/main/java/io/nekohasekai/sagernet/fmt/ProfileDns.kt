package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.isIpAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

object ProfileDns {
    const val INHERIT = ""
    const val SYSTEM = "local"
    const val IMPORTED = "@import"
    val providers = mapOf(
        "https://1.1.1.1/dns-query" to "Cloudflare",
        "https://dns.google/dns-query" to "Google Public DNS",
        "https://dns.quad9.net/dns-query" to "Quad9"
    )

    private fun validIp(host: String): Boolean {
        if (':' in host) return host.all { it in "0123456789abcdefABCDEF:." } &&
            "https://[$host]".toHttpUrlOrNull() != null
        return host.isIpAddress() && host.split('.').none { it.length > 1 && it.startsWith('0') }
    }

    fun validAddress(address: String): Boolean {
        if (address.isBlank() || address.any { it.isWhitespace() || it.isISOControl() }) return false
        if ("://" !in address) return validIp(address)
        val uri = runCatching { URI(address) }.getOrNull() ?: return false
        if (uri.scheme !in listOf("udp", "tcp", "tls", "https")) return false
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawAuthority?.endsWith(':') == true || uri.port != -1 && uri.port !in 1..65535 ||
            uri.scheme != "https" && !uri.rawPath.isNullOrEmpty()) return false
        val host = uri.host?.removeSurrounding("[", "]") ?: return false
        return validIp(host) || ('.' in host && host.length <= 253 && host.any { it.isLetter() } &&
            host.split('.').all { label -> label.length in 1..63 && label.first() != '-' &&
                label.last() != '-' && label.all { it.isLetterOrDigit() || it == '-' } })
    }

    // WireGuard DNS lists may also contain search suffixes. Use the first IP resolver.
    fun imported(profile: ProxyEntity?): String? = profile?.wgBean?.importedDns
        ?.split(',', '\n')?.map { it.trim() }?.firstOrNull(::validIp)

    fun resolve(choice: String, global: String, profile: ProxyEntity): List<String> {
        if (choice == INHERIT) return global.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith('#') }.toList()
        val address = if (choice == IMPORTED) imported(profile) else choice
        if (address == SYSTEM) return listOf(SYSTEM)
        require(address != null && validAddress(address)) { app.getString(R.string.profile_dns_invalid) }
        // A bare IPv6 literal starting with a hex letter can be parsed as a URL scheme by Go.
        return listOf(if (':' in address && "://" !in address) "udp://[$address]" else address)
    }
}
