package dev.surgebridge.core


enum class Severity { INFO, WARNING, ERROR }
data class SourceLocation(val source: String = "profile", val line: Int = 0) {
    /** Resource URLs may carry credentials in userinfo or signed query parameters. */
    fun forDisplay(): SourceLocation {
        if (!source.contains("://")) return this
        val safe = runCatching {
            val uri = java.net.URI(source)
            val file = uri.path.orEmpty().substringAfterLast('/').takeIf {
                it.matches(Regex("[A-Za-z0-9_.-]{1,100}\\.(?:conf|list|txt|rules|srs)", RegexOption.IGNORE_CASE))
            }
            listOfNotNull(uri.host, file).joinToString("/")
        }.getOrNull().orEmpty().ifBlank { "规则资源" }
        return copy(source = safe)
    }
}
data class Diagnostic(val code: String, val message: String, val severity: Severity, val location: SourceLocation = SourceLocation())
data class Proxy(val name: String, val protocol: String, val server: String, val port: Int, val options: Map<String, String> = emptyMap(), val location: SourceLocation = SourceLocation())
data class PolicyGroup(val name: String, val type: String, val members: List<String>, val options: Map<String, String> = emptyMap(), val location: SourceLocation = SourceLocation())
data class Condition(
    val type: String, val value: String = "", val children: List<Condition> = emptyList(),
    val noResolve: Boolean = false, val source: SourceLocation? = null,
    val expandedSet: Boolean = false, val declaredExpression: String? = null
) {
    internal fun expression(): String {
        declaredExpression?.let { return it }
        if (children.isNotEmpty()) return children.joinToString(prefix = "$type,(", postfix = ")") { "(${it.expression()})" }
        val displayValue = if (type in setOf("RULE-SET", "DOMAIN-SET")) SourceLocation(value).forDisplay().source else value
        return listOf(type, displayValue).filter { it.isNotEmpty() }.joinToString(",")
    }
}
data class Rule(val condition: Condition, val policy: String, val options: List<String> = emptyList(), val location: SourceLocation = SourceLocation())
data class HostMapping(val pattern: String, val values: List<String>, val location: SourceLocation = SourceLocation())
data class IgnoredEntry(val section: String, val text: String, val location: SourceLocation)
data class Profile(
    val general: Map<String, String> = emptyMap(),
    val proxies: List<Proxy> = emptyList(),
    val groups: List<PolicyGroup> = emptyList(),
    val rules: List<Rule> = emptyList(),
    val hosts: List<HostMapping> = emptyList(),
    val inlineRuleSets: Map<String, List<Condition>> = emptyMap(),
    val ignored: List<IgnoredEntry> = emptyList()
)
data class ParseResult(val profile: Profile, val diagnostics: List<Diagnostic>) {
    val hasErrors: Boolean get() = diagnostics.any { it.severity == Severity.ERROR }
}
data class AppOverride(val packageName: String, val policy: String)
data class DomainOverride(val host: String, val suffix: Boolean, val policy: String)
data class RuntimeOverrides(
    val apps: List<AppOverride> = emptyList(),
    val selections: Map<String, String> = emptyMap(),
    val credentials: Map<String, Map<String, String>> = emptyMap(),
    val mode: RoutingMode = RoutingMode.RULE_BASED,
    val globalTarget: String? = null,
    val domains: List<DomainOverride> = emptyList(),
    val ipv6Mode: Ipv6Mode? = null
)
/** Zero-based native terminal rule index is the key in CompileResult.ruleAttributions. */
data class RuleAttribution(
    val description: String, val policy: String, val location: SourceLocation? = null, val hidePolicy: Boolean = false,
    private val domains: Map<String, IndexedValue<RuleAttribution>> = emptyMap(),
    private val matchSuffix: Boolean = false
) {
    /** The first matching source line wins, even when a later suffix is more specific. */
    fun forHost(host: String): RuleAttribution {
        if (domains.isEmpty()) return this
        var name = host.trimEnd('.').lowercase(java.util.Locale.ROOT)
        if (name.any { it.code > 127 }) name = RuleHosts.normalize(name) ?: return this
        var best = domains[name]
        if (matchSuffix) {
            while ('.' in name) {
                name = name.substringAfter('.')
                val parent = domains[name] ?: continue
                if (best == null || parent.index < best.index) best = parent
            }
        }
        return best?.value ?: this
    }
}
data class CompileResult(val json: String?, val diagnostics: List<Diagnostic>, val ruleSources: Map<String, SourceLocation> = emptyMap(), val ruleAttributions: Map<Int, RuleAttribution> = emptyMap()) {
    val canActivate: Boolean get() = json != null && diagnostics.none { it.severity == Severity.ERROR }
}

/** Dependency content is supplied explicitly. Parsing/compilation never performs network I/O. */
interface ResourceResolver {
    fun read(reference: String): String?
    companion object {
        operator fun invoke(reader: (String) -> String?): ResourceResolver = object : ResourceResolver {
            override fun read(reference: String): String? = reader(reference)
        }
    }
}
