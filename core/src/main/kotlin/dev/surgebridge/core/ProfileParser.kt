package dev.surgebridge.core

import java.util.Locale

/** Stateful lexing is required: URLs, quoted passwords and logical rules contain delimiters. */
internal object SurgeSyntax {
    fun stripComment(raw: String): String {
        var quote: Char? = null
        var escaped = false
        for (i in raw.indices) {
            val c = raw[i]
            if (escaped) { escaped = false; continue }
            if (quote != null && c == '\\') { escaped = true; continue }
            if (quote != null) { if (c == quote) quote = null; continue }
            if (c == '"' || c == '\'') { quote = c; continue }
            if ((i == 0 || raw[i - 1].isWhitespace()) && (c == '#' || c == ';' || (c == '/' && raw.getOrNull(i + 1) == '/'))) return raw.substring(0, i).trim()
        }
        require(quote == null) { "Unterminated quoted value" }
        return raw.trim()
    }

    fun split(value: String, delimiter: Char = ','): List<String> {
        val result = mutableListOf<String>()
        var quote: Char? = null
        var escaped = false
        var depth = 0
        var start = 0
        for (i in value.indices) {
            val c = value[i]
            if (escaped) { escaped = false; continue }
            if (quote != null && c == '\\') { escaped = true; continue }
            if (quote != null) { if (c == quote) quote = null; continue }
            if (c == '"' || c == '\'') { quote = c; continue }
            when (c) {
                '(' -> { depth++; require(depth <= 64) { "Expression exceeds nesting limit" } }
                ')' -> { depth--; require(depth >= 0) { "Unbalanced parentheses" } }
                delimiter -> if (depth == 0) { result.add(value.substring(start, i).trim()); start = i + 1 }
            }
        }
        require(quote == null && depth == 0) { "Unterminated quote or parentheses" }
        result.add(value.substring(start).trim())
        return result
    }

    fun unquote(value: String): String {
        val v = value.trim()
        if (v.length < 2 || (v.first() != '"' && v.first() != '\'') || v.last() != v.first()) return v
        val result = StringBuilder()
        var i = 1
        while (i < v.lastIndex) {
            if (v[i] == '\\' && i + 1 < v.lastIndex && (v[i + 1] == v.first() || v[i + 1] == '\\')) i++
            result.append(v[i++])
        }
        return result.toString()
    }

    fun assignment(line: String): Pair<String, String> {
        var quote: Char? = null
        var escaped = false
        for (i in line.indices) {
            val c = line[i]
            if (escaped) { escaped = false; continue }
            if (quote != null && c == '\\') { escaped = true; continue }
            if (quote != null) { if (quote == c) quote = null; continue }
            if (c == '"' || c == '\'') { quote = c; continue }
            if (c == '=') {
                val key = unquote(line.substring(0, i))
                require(key.isNotEmpty()) { "Empty assignment name" }
                return key to line.substring(i + 1).trim()
            }
        }
        throw IllegalArgumentException("Expected name = value")
    }

    fun options(tokens: List<String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        tokens.forEach {
            val (key, value) = assignment(it)
            val normalized = key.toLowerCase(Locale.ROOT)
            require(normalized !in result) { "Duplicate option '$normalized'" }
            result[normalized] = unquote(value)
        }
        return result
    }

    fun condition(text: String, allowNoResolve: Boolean = false): Condition {
        var input = text.trim()
        while (input.startsWith('(') && input.endsWith(')') && split(input).size == 1) {
            input = input.substring(1, input.lastIndex)
        }
        val rawParts = split(input)
        val noResolve = allowNoResolve && rawParts.last().equals("no-resolve", ignoreCase = true)
        val parts = if (noResolve) rawParts.dropLast(1) else rawParts
        val kind = parts.first().toUpperCase(Locale.ROOT)
        if (kind in setOf("AND", "OR", "NOT")) {
            require(parts.size == 2) { "$kind requires parenthesized conditions" }
            val expression = parts[1]
            require(expression.startsWith('(') && expression.endsWith(')')) { "$kind requires parentheses" }
            val children = if (kind == "NOT") listOf(condition(expression)) else split(expression.substring(1, expression.lastIndex)).map { condition(it) }
            require(children.isNotEmpty() && (kind == "NOT" || children.size >= 2)) { "$kind has insufficient operands" }
            return Condition(kind, children = children, noResolve = noResolve)
        }
        if (kind == "FINAL") { require(parts.size == 1) { "FINAL has no match expression" }; return Condition(kind) }
        require(parts.size == 2 && unquote(parts[1]).isNotEmpty()) { "$kind requires one match expression" }
        return Condition(kind, unquote(parts[1]), noResolve = noResolve)
    }
}

class ProfileParser {
    fun parse(text: String, source: String = "profile"): ParseResult {
        if (text.length > 10 * 1024 * 1024) return ParseResult(Profile(), listOf(Diagnostic("PROFILE_TOO_LARGE", "Profile exceeds the 10 MiB limit", Severity.ERROR, SourceLocation(source))))
        val general = linkedMapOf<String, String>()
        val proxies = mutableListOf<Proxy>()
        val groups = mutableListOf<PolicyGroup>()
        val rules = mutableListOf<Rule>()
        val hosts = mutableListOf<HostMapping>()
        val ignored = mutableListOf<IgnoredEntry>()
        val inlineSets = linkedMapOf<String, MutableList<Condition>>()
        val diagnostics = mutableListOf<Diagnostic>()
        var section = ""
        fun report(code: String, message: String, severity: Severity, at: SourceLocation) { diagnostics.add(Diagnostic(code, message, severity, at)) }
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
            val at = SourceLocation(source, index + 1)
            if (index >= 100000) {
                if (index == 100000) report("PROFILE_TOO_LARGE", "Profile exceeds the 100000 line limit", Severity.ERROR, at)
                return@forEachIndexed
            }
            try {
                val line = SurgeSyntax.stripComment(raw)
                if (line.isEmpty()) return@forEachIndexed
                if (line.startsWith('[')) {
                    require(line.endsWith(']')) { "Malformed section header" }
                    section = line.substring(1, line.lastIndex).trim()
                    require(section.isNotBlank()) { "Empty section name" }
                    if (section.startsWith("Ruleset ", ignoreCase = true)) inlineSets.getOrPut(section.substringAfter(' ').trim()) { mutableListOf() }
                    return@forEachIndexed
                }
                when (section.toLowerCase(Locale.ROOT)) {
                    "general" -> {
                        val (key, value) = SurgeSyntax.assignment(line)
                        val normalized = key.toLowerCase(Locale.ROOT)
                        if (general.containsKey(normalized)) report("DUPLICATE_GENERAL", "Later value replaces '$normalized'", Severity.WARNING, at)
                        general[normalized] = SurgeSyntax.unquote(value)
                    }
                    "proxy" -> proxies.add(parseProxy(line, at))
                    "proxy group" -> {
                        val (name, body) = SurgeSyntax.assignment(line)
                        val tokens = SurgeSyntax.split(body)
                        require(tokens.isNotEmpty() && tokens[0].isNotEmpty()) { "Missing group type" }
                        val members = mutableListOf<String>()
                        val opts = mutableListOf<String>()
                        tokens.drop(1).forEach { token ->
                            // Member names may contain '=' when quoted; only unquoted assignments are options.
                            if (!token.startsWith('"') && !token.startsWith('\'') && token.contains('=')) opts.add(token) else members.add(SurgeSyntax.unquote(token))
                        }
                        require(members.none { it.isBlank() }) { "Empty group member" }
                        groups.add(PolicyGroup(name, tokens[0].toLowerCase(Locale.ROOT), members, SurgeSyntax.options(opts), at))
                    }
                    "rule" -> {
                        val rule = parseRule(line, at)
                        if (containsHttpCondition(rule.condition)) {
                            ignored.add(IgnoredEntry(section, "${rule.condition.type} rule omitted", at))
                            report("HTTP_RULE_IGNORED", "HTTP content rules are not applied by this client", Severity.WARNING, at)
                        } else {
                            rules.add(rule)
                            if (containsProcess(rule.condition)) report("PROCESS_BINDING_REQUIRED", "Mac process rule requires an Android App binding", Severity.WARNING, at)
                        }
                    }
                    "host" -> {
                        val (name, value) = SurgeSyntax.assignment(line)
                        hosts.add(HostMapping(name, SurgeSyntax.split(value).map { SurgeSyntax.unquote(it) }, at))
                    }
                    "" -> report("MISSING_SECTION", "Content must follow a section header", Severity.ERROR, at)
                    else -> {
                        if (section.startsWith("Ruleset ", ignoreCase = true)) {
                            val name = section.substringAfter(' ').trim()
                            inlineSets.getOrPut(name) { mutableListOf() }.add(SurgeSyntax.condition(line, allowNoResolve = true).copy(source = at))
                        } else {
                            // Do not retain arbitrary ignored payloads: these can contain private keys and passwords.
                            ignored.add(IgnoredEntry(section, "Content omitted", at))
                            val harmless = section.toLowerCase(Locale.ROOT) in setOf("mitm", "url rewrite", "header rewrite", "body rewrite", "map local", "script", "panel")
                            report("SECTION_IGNORED", "Section [$section] is not executed", if (harmless) Severity.WARNING else Severity.ERROR, at)
                        }
                    }
                }
            } catch (e: IllegalArgumentException) {
                // Messages from syntax routines only describe grammar; never include the original line.
                report("SYNTAX_ERROR", e.message ?: "Invalid syntax", Severity.ERROR, at)
            }
        }
        return ParseResult(Profile(general, proxies, groups, rules, hosts, inlineSets, ignored), diagnostics)
    }

    internal fun parseProxy(line: String, at: SourceLocation): Proxy {
        val (name, body) = SurgeSyntax.assignment(line)
        val p = SurgeSyntax.split(body)
        require(p.size >= 3) { "Proxy requires protocol, server and port" }
        val port = p[2].toIntOrNull()
        require(port != null && port in 1..65535) { "Proxy port must be 1–65535" }
        require(p[1].isNotBlank()) { "Proxy server must not be empty" }
        return Proxy(name, p[0].toLowerCase(Locale.ROOT), SurgeSyntax.unquote(p[1]), port, SurgeSyntax.options(p.drop(3)), at)
    }

    internal fun parseRule(line: String, at: SourceLocation): Rule {
        val tokens = SurgeSyntax.split(line)
        val type = tokens.first().toUpperCase(Locale.ROOT)
        val policyIndex = if (type == "FINAL") 1 else 2
        require(tokens.size > policyIndex) { "Rule requires a target policy" }
        val expression = tokens.take(policyIndex).joinToString(",")
        val policy = SurgeSyntax.unquote(tokens[policyIndex])
        require(policy.isNotBlank()) { "Empty rule target policy" }
        return Rule(SurgeSyntax.condition(expression), policy, tokens.drop(policyIndex + 1).map { it.toLowerCase(Locale.ROOT) }, at)
    }

    private fun containsHttpCondition(c: Condition): Boolean = c.type in setOf("USER-AGENT", "URL-REGEX") || c.children.any { containsHttpCondition(it) }
    private fun containsProcess(c: Condition): Boolean = c.type == "PROCESS-NAME" || c.children.any { containsProcess(it) }
}
