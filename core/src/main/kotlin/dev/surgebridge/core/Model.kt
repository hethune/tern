package dev.surgebridge.core


enum class Severity { INFO, WARNING, ERROR }
data class SourceLocation(val source: String = "profile", val line: Int = 0)
data class Diagnostic(val code: String, val message: String, val severity: Severity, val location: SourceLocation = SourceLocation())
data class Proxy(val name: String, val protocol: String, val server: String, val port: Int, val options: Map<String, String> = emptyMap(), val location: SourceLocation = SourceLocation())
data class PolicyGroup(val name: String, val type: String, val members: List<String>, val options: Map<String, String> = emptyMap(), val location: SourceLocation = SourceLocation())
data class Condition(val type: String, val value: String = "", val children: List<Condition> = emptyList(), val noResolve: Boolean = false)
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
data class RuntimeOverrides(
    val apps: List<AppOverride> = emptyList(),
    val selections: Map<String, String> = emptyMap(),
    val credentials: Map<String, Map<String, String>> = emptyMap()
)
data class CompileResult(val json: String?, val diagnostics: List<Diagnostic>, val ruleSources: Map<String, SourceLocation> = emptyMap()) {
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
