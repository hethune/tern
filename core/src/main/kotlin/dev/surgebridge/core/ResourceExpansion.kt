package dev.surgebridge.core

import java.net.URI
import java.util.Locale

/** Expands dependencies in memory. Resolver implementations control local access, cache and network. */
class ProfileExpander(private val maxDepth: Int = 32, private val maxEntries: Int = 100000) {
    fun expand(result: ParseResult, resolver: ResourceResolver): ParseResult {
        val diagnostics = (result.diagnostics + CapabilityRegistry.validate(result.profile, requireResolved = false)).toMutableList()
        val original = result.profile
        val proxies = original.proxies.toMutableList()
        val loaded = linkedMapOf<String, String>()
        var entries = 0
        var resourceCharacters = 0L
        fun error(code: String, message: String, at: SourceLocation) { diagnostics.add(Diagnostic(code, message, Severity.ERROR, at)) }
        fun canonical(reference: String, base: String): String {
            if (original.inlineRuleSets.containsKey(reference)) return reference
            if (reference.startsWith("https://") || reference.startsWith("http://")) return reference
            return try {
                if (!base.startsWith("content://")) URI(base).resolve(reference).normalize().toString() else reference
            } catch (_: Exception) { reference }
        }
        fun read(reference: String, base: String, at: SourceLocation): Pair<String, String>? {
            val key = canonical(reference, base)
            if (key.contains("://") && !key.startsWith("https://")) { error("INSECURE_RESOURCE", "Remote configuration dependencies require HTTPS", at); return null }
            val content = try {
                loaded[key] ?: resolver.read(key)?.also {
                    resourceCharacters += it.length
                    if (loaded.size >= 1024 || resourceCharacters > 20L * 1024 * 1024) throw IllegalArgumentException("Dependency budget exceeded")
                    loaded[key] = it
                }
            } catch (_: Exception) { null }
            if (content == null) { error("RESOURCE_UNAVAILABLE", "Required resource is unavailable; bind a local file or refresh its cache", at); return null }
            if (content.length > 10 * 1024 * 1024) { error("RESOURCE_TOO_LARGE", "Resource exceeds the 10 MiB limit", at); return null }
            return key to content
        }
        fun combine(children: List<Condition>): Condition = if (children.size == 1) children.first() else Condition("OR", children = children, expandedSet = true)
        fun expandCondition(c: Condition, base: String, stack: List<String>, at: SourceLocation): Condition {
            if (stack.size > maxDepth || ++entries > maxEntries) { error("RESOURCE_LIMIT", "Dependency expansion exceeds its depth or entry limit", at); return c }
            if (c.type !in setOf("RULE-SET", "DOMAIN-SET")) {
                if (c.children.isEmpty()) return c
                return c.copy(children = c.children.map { expandCondition(it, base, stack, at) }, declaredExpression = c.expression())
            }
            val key = canonical(c.value, base)
            if (key in stack) { error("RESOURCE_CYCLE", "Rule resources contain a circular reference", at); return c }
            val inline = original.inlineRuleSets[key]
            if (inline != null) {
                if (inline.any { containsExcluded(it) }) error("RESOURCE_SYNTAX", "HTTP/process/FINAL conditions cannot be expanded in a rule set", at)
                return combine(inline.map { expandCondition(it, base, stack + key, at) }).let { it.copy(noResolve = c.noResolve || it.noResolve) }
            }
            if (key == "LAN") return Condition("OR", children = listOf(Condition("DOMAIN-SUFFIX", "local")) + listOf(
                "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4", "255.255.255.255/32"
            ).map { Condition("IP-CIDR", it) } + listOf("::1/128", "fc00::/7", "fe80::/10").map { Condition("IP-CIDR6", it) }, noResolve = c.noResolve)
            if (key == "SYSTEM") { error("PLATFORM_RULE_SET", "SYSTEM is specific to Apple platforms and has no Android equivalent", at); return c }
            val resource = read(c.value, base, at) ?: return c
            val children = mutableListOf<Condition>()
            resource.second.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
                val loc = SourceLocation(resource.first, index + 1)
                try {
                    val line = SurgeSyntax.stripComment(raw)
                    if (line.isNotEmpty()) {
                        val condition = if (c.type == "DOMAIN-SET") {
                            require(!line.contains(',') && !line.contains('*') && !line.any { it.isWhitespace() }) { "Domain-set entries must be exact domains or leading-dot suffixes" }
                            if (line.startsWith('.')) Condition("DOMAIN-SUFFIX", line.substring(1)) else Condition("DOMAIN", line)
                        } else SurgeSyntax.condition(line, allowNoResolve = true)
                        require(!containsExcluded(condition)) { "HTTP/process/FINAL rules cannot be expanded in a rule set" }
                        children.add(expandCondition(condition.copy(source = loc), resource.first, stack + key, loc))
                    }
                } catch (e: IllegalArgumentException) {
                    error("RESOURCE_SYNTAX", e.message ?: "Invalid rule-set syntax", loc)
                }
            }
            if (children.isEmpty()) error("EMPTY_RULE_SET", "Rule resource contains no usable conditions", at)
            return combine(children).let { it.copy(noResolve = c.noResolve || it.noResolve) }
        }

        // Load external proxy declarations before groups are expanded so all-proxy lists are complete.
        val knownPolicyNames = (proxies.map { it.name } + original.groups.map { it.name } + listOf("DIRECT", "REJECT")).toMutableSet()
        val importedMembers = mutableMapOf<String, List<String>>()
        val policiesBySource = mutableMapOf<String, List<String>>()
        original.groups.forEach { group ->
            group.options["policy-path"]?.let { path ->
                val resource = read(path, group.location.source, group.location)
                if (resource != null && policiesBySource.containsKey(resource.first)) {
                    importedMembers[group.name] = policiesBySource.getValue(resource.first)
                } else if (resource != null) {
                    val hasSections = resource.second.lineSequence().any { it.trim().equals("[Proxy]", ignoreCase = true) }
                    var inProxy = !hasSections
                    val names = mutableListOf<String>()
                    resource.second.lineSequence().forEachIndexed { index, raw ->
                        val at = SourceLocation(resource.first, index + 1)
                        try {
                            val line = SurgeSyntax.stripComment(raw)
                            if (line.startsWith('[')) { inProxy = line.equals("[Proxy]", ignoreCase = true); return@forEachIndexed }
                            if (inProxy && line.isNotEmpty()) {
                                val proxy = ProfileParser().parseProxy(line, at)
                                if (!knownPolicyNames.add(proxy.name)) {
                                    diagnostics.add(Diagnostic("DUPLICATE_EXTERNAL_POLICY", "Duplicate external policy '${proxy.name}' was skipped", Severity.WARNING, at))
                                } else {
                                    require(++entries <= maxEntries) { "Too many external policies" }
                                    proxies.add(proxy)
                                    names.add(proxy.name)
                                }
                            }
                        } catch (e: IllegalArgumentException) { error("EXTERNAL_POLICY_SYNTAX", e.message ?: "Invalid external policy", at) }
                    }
                    importedMembers[group.name] = names
                    policiesBySource[resource.first] = names
                }
            }
        }
        val byName = original.groups.associateBy { it.name }
        val expandedGroups = mutableMapOf<String, PolicyGroup>()
        fun expandGroup(name: String, stack: Set<String>): PolicyGroup? {
            if (stack.size > maxDepth) { error("GROUP_INCLUDE_LIMIT", "Group inclusion exceeds nesting limit", byName[name]?.location ?: SourceLocation()); return null }
            if (name in stack) { error("GROUP_INCLUDE_CYCLE", "Group inclusion contains a cycle involving '$name'", byName[name]?.location ?: SourceLocation()); return null }
            expandedGroups[name]?.let { return it }
            val group = byName[name] ?: return null
            val dynamic = mutableListOf<String>()
            dynamic.addAll(importedMembers[name] ?: emptyList())
            if (group.options["include-all-proxies"] == "true") dynamic.addAll(proxies.map { it.name })
            group.options["include-other-group"]?.let { other ->
                val included = expandGroup(other, stack + name)
                if (included == null) error("MISSING_INCLUDED_GROUP", "Included group '$other' is unavailable", group.location) else dynamic.addAll(included.members)
            }
            val filter = group.options["policy-regex-filter"]?.let {
                try { Regex(it) } catch (_: IllegalArgumentException) { error("INVALID_POLICY_FILTER", "Policy filter is not a valid regular expression", group.location); null }
            }
            val members = (group.members + dynamic.filter { filter == null || filter.containsMatchIn(it) }).distinct()
            // Dynamic-source options have been consumed. Retain execution parameters for group controller.
            val consumed = setOf("policy-path", "include-all-proxies", "include-other-group", "policy-regex-filter", "update-interval")
            val expanded = group.copy(members = members, options = group.options.filterKeys { it !in consumed })
            expandedGroups[name] = expanded
            return expanded
        }
        val groups = original.groups.map { expandGroup(it.name, emptySet()) ?: it }
        val rules = original.rules.map { it.copy(condition = expandCondition(it.condition, it.location.source, emptyList(), it.location)) }
        val profile = original.copy(proxies = proxies, groups = groups, rules = rules)
        return ParseResult(profile, (diagnostics + CapabilityRegistry.validate(profile)).distinct())
    }

    private fun containsExcluded(c: Condition): Boolean = c.type in setOf("USER-AGENT", "URL-REGEX", "PROCESS-NAME", "FINAL") || c.children.any { containsExcluded(it) }
}
