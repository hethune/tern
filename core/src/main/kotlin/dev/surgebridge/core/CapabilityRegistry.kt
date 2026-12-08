package dev.surgebridge.core

/** The UI and import pipeline use the same vocabulary as the compiler. Unknown semantics fail closed. */
object CapabilityRegistry {
    val protocols = setOf("ss", "vmess", "trojan", "http", "https", "socks5")
    val groupTypes = setOf("select", "url-test", "fallback")
    val ruleTypes = setOf("DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "IP-CIDR", "IP-CIDR6", "GEOIP", "DEST-PORT", "PROTOCOL", "FINAL", "AND", "OR", "NOT", "RULE-SET", "DOMAIN-SET", "PROCESS-NAME")
    val supportedGeneral = setOf("dns-server", "encrypted-dns-server", "loglevel", "internet-test-url", "proxy-test-url", "test-timeout", "ipv6-vif")
    val adaptedGeneral = setOf("skip-proxy", "ipv6")
    val groupOptions = setOf("policy-path", "include-all-proxies", "include-other-group", "policy-regex-filter", "update-interval", "interval", "tolerance", "timeout", "evaluate-before-use", "no-alert", "url")

    fun validate(profile: Profile, requireResolved: Boolean = true): List<Diagnostic> {
        val out = mutableListOf<Diagnostic>()
        fun error(code: String, message: String, at: SourceLocation = SourceLocation()) { out.add(Diagnostic(code, message, Severity.ERROR, at)) }
        fun warning(code: String, message: String, at: SourceLocation = SourceLocation()) { out.add(Diagnostic(code, message, Severity.WARNING, at)) }
        val defined = linkedSetOf("DIRECT", "REJECT")
        profile.proxies.forEach { p ->
            if (!defined.add(p.name)) error("DUPLICATE_POLICY", "Policy name '${p.name}' is duplicated or reserved", p.location)
            if (p.protocol !in protocols) error("UNSUPPORTED_PROTOCOL", "Protocol '${p.protocol}' is not supported", p.location)
        }
        profile.groups.forEach { g ->
            if (!defined.add(g.name)) error("DUPLICATE_POLICY", "Policy name '${g.name}' is duplicated or reserved", g.location)
            if (g.type !in groupTypes) error("UNSUPPORTED_GROUP", "Group type '${g.type}' is not supported", g.location)
            g.options.keys.filter { it !in groupOptions }.forEach { error("UNSUPPORTED_GROUP_OPTION", "Group option '$it' is not supported", g.location) }
            if (requireResolved && g.members.isEmpty()) error("EMPTY_GROUP", "Group '${g.name}' has no members", g.location)
            for (key in listOf("interval", "update-interval", "timeout")) g.options[key]?.let { if (it.toDoubleOrNull()?.let { n -> n.isFinite() && n > 0 } != true) error("INVALID_GROUP_OPTION", "$key must be positive", g.location) }
            g.options["tolerance"]?.let { if (it.toIntOrNull()?.let { n -> n >= 0 } != true) error("INVALID_GROUP_OPTION", "tolerance must be a nonnegative integer", g.location) }
            for (key in listOf("include-all-proxies", "evaluate-before-use", "no-alert")) g.options[key]?.let { if (it !in listOf("true", "false")) error("INVALID_GROUP_OPTION", "$key must be true or false", g.location) }
            if (g.type == "select" && g.options.keys.any { it in setOf("interval", "tolerance", "timeout", "evaluate-before-use") }) error("INVALID_GROUP_OPTION", "Testing options are not valid on a select group", g.location)
            if ("url" in g.options) warning("LEGACY_GROUP_URL", "Group url is a legacy option; configure proxy-test-url or node test-url", g.location)
        }
        if (requireResolved) {
            profile.groups.forEach { g -> g.members.filter { it !in defined }.forEach { error("MISSING_POLICY", "Group '${g.name}' references unknown policy '$it'", g.location) } }
            profile.rules.forEach { r -> if (r.policy !in defined) error("MISSING_POLICY", "Rule references unknown policy '${r.policy}'", r.location) }
            val groups = profile.groups.associateBy { it.name }
            val done = mutableSetOf<String>()
            fun visit(name: String, stack: Set<String>) {
                if (stack.size > 64) { error("GROUP_DEPTH", "Group nesting exceeds 64 levels", groups[name]?.location ?: SourceLocation()); return }
                if (name in stack) { error("GROUP_CYCLE", "Policy groups contain a cycle involving '$name'", groups[name]?.location ?: SourceLocation()); return }
                if (!done.add(name)) return
                groups[name]?.members?.filter { it in groups }?.forEach { visit(it, stack + name) }
            }
            groups.keys.forEach { visit(it, emptySet()) }
        }
        profile.general.forEach { (key, value) ->
            when {
                key == "ipv6-vif" && parseIpv6Vif(value) == null -> error("INVALID_GENERAL", "ipv6-vif must be disabled, off, auto or always")
                key == "ipv6" && !value.equals("true", true) && !value.equals("false", true) -> error("INVALID_GENERAL", "ipv6 must be true or false")
                key == "ipv6" -> warning("PLATFORM_GENERAL", "Surge's ipv6 DNS preference is not applied. Tern uses ipv6-vif for the Android tunnel and its client DNS.")
                key in adaptedGeneral -> warning("PLATFORM_GENERAL", "'$key' is not a routing override; Android uses its VPN capture policy")
                key !in supportedGeneral -> error("UNSUPPORTED_GENERAL", "General option '$key' is not supported")
            }
        }
        profile.general["test-timeout"]?.let { if (it.toDoubleOrNull()?.let { n -> n.isFinite() && n > 0 } != true) error("INVALID_GENERAL", "test-timeout must be positive") }
        val finals = profile.rules.filter { it.condition.type == "FINAL" }
        if (finals.isEmpty()) error("MISSING_FINAL", "A FINAL policy is required; no implicit direct fallback is added")
        if (finals.size > 1) error("MULTIPLE_FINAL", "Only one FINAL rule is permitted", finals.last().location)
        val finalIndex = profile.rules.indexOfFirst { it.condition.type == "FINAL" }
        if (finalIndex >= 0 && finalIndex != profile.rules.lastIndex) error("FINAL_NOT_LAST", "FINAL must be the last rule", profile.rules[finalIndex].location)
        fun check(c: Condition, at: SourceLocation) {
            if (c.type !in ruleTypes) error("UNSUPPORTED_RULE", "Rule type '${c.type}' is not supported", at)
            if (requireResolved && c.type in setOf("RULE-SET", "DOMAIN-SET")) error("UNRESOLVED_RESOURCE", "Rule resource has not been expanded", at)
            if (c.type == "PROTOCOL" && c.value.toUpperCase(java.util.Locale.ROOT) !in setOf("TCP", "UDP")) error("UNSUPPORTED_PROTOCOL_MATCH", "Only TCP and UDP protocol matching is supported", at)
            if (c.type == "GEOIP" && !Regex("[A-Za-z]{2}").matches(c.value)) error("INVALID_GEOIP", "GEOIP requires a two-letter country code", at)
            if (c.type == "DEST-PORT" && c.value.toIntOrNull()?.let { it in 1..65535 } != true) error("INVALID_PORT", "DEST-PORT requires a port from 1 to 65535", at)
            if (c.type in setOf("AND", "OR") && c.children.isEmpty()) error("EMPTY_LOGICAL_RULE", "Logical rule has no children", at)
            if (c.type == "NOT" && c.children.size != 1) error("INVALID_NOT", "NOT requires exactly one condition", at)
            c.children.forEach { check(it, at) }
        }
        profile.rules.forEach { r ->
            check(r.condition, r.location)
            r.options.filter { it != "no-resolve" }.forEach { error("UNSUPPORTED_RULE_OPTION", "Rule option '$it' is not supported", r.location) }
        }
        return out.distinct()
    }
}
