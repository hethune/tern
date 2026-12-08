package dev.surgebridge.core

import java.net.IDN
import java.net.URI
import java.util.Locale

object RuleHosts {
    private val publicSuffixes: Set<String> by lazy {
        val stream = checkNotNull(RuleHosts::class.java.getResourceAsStream("/dev/surgebridge/core/public_suffix_list.txt"))
        stream.bufferedReader().useLines { lines -> lines.filter { it.isNotEmpty() && !it.startsWith("//") }.toHashSet() }
    }
    private val ipv4Piece = Regex("(?:[0-9]+|0x[0-9a-f]+)")

    /** Accept a hostname, a host:port, or a pasted URL. Never resolve the name. */
    fun normalize(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        val uri = try {
            URI(if ("://" in text || text.startsWith("//")) text else "//$text")
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        val authority = uri.rawAuthority?.substringAfterLast('@') ?: return null
        val rawHost = authority.substringBefore(':')
        if (':' in authority) {
            val port = authority.substringAfter(':')
            if (port.isEmpty() || !port.all { it in '0'..'9' } || port.toIntOrNull() !in 0..65535) return null
        }
        val host = try {
            IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT).removeSuffix(".")
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (host.isEmpty() || host.length > 253) return null
        val labels = host.split('.')
        if (labels.any { it.isEmpty() } || labels.all(ipv4Piece::matches)) return null
        return host
    }

    /** Suffix-rule choices in display order. No answer may include an entire public suffix. */
    fun scopes(host: String): List<String> {
        val name = normalize(host) ?: return emptyList()
        val parents = generateSequence(name) { it.substringAfter('.', "").ifEmpty { null } }.toList()
        val exception = parents.indexOfFirst { "!$it" in publicSuffixes }
        if (exception >= 0) return parents.take(exception + 1)
        val suffix = parents.indexOfFirst { label ->
            label in publicSuffixes || ('.' in label && "*.${label.substringAfter('.')}" in publicSuffixes)
        }
        // The implicit "*" rule makes the last label a public suffix for unknown TLDs.
        return parents.take(if (suffix >= 0) suffix else parents.lastIndex)
    }

    fun matches(rule: DomainOverride, host: String): Boolean {
        val name = normalize(host) ?: return false
        return name == rule.host || (rule.suffix && name.endsWith(".${rule.host}"))
    }
}

fun RuntimeOverrides.withDomainPolicy(host: String, suffix: Boolean, policy: String?): RuntimeOverrides {
    val name = requireNotNull(RuleHosts.normalize(host)) { "请输入有效域名" }
    require(!suffix || name in RuleHosts.scopes(name)) { "不能为公共后缀创建域名范围规则" }
    val remaining = domains.filterNot { it.host == name && it.suffix == suffix }
    val updated = if (policy == null) remaining else listOf(DomainOverride(name, suffix, policy)) + remaining
    return copy(domains = updated)
}
