package dev.surgebridge.core

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.net.IDN
import java.net.InetAddress
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** Pure, deterministic compiler. It never reads files, resolves DNS or contacts a server. */
class ProfileCompiler {
    fun compile(profile: Profile, overrides: RuntimeOverrides = RuntimeOverrides()): CompileResult = Session(profile, overrides).compile()

    private class Session(val profile: Profile, val overrides: RuntimeOverrides) {
        private val diagnostics = mutableListOf<Diagnostic>()
        private val sources = linkedMapOf<String, SourceLocation>()
        private val attributions = linkedMapOf<Int, RuleAttribution>()
        private val countries = linkedSetOf<String>()
        private val names = (profile.proxies.map { it.name } + profile.groups.map { it.name } + listOf("DIRECT", "REJECT")).toSet()
        private val allocated = names.toMutableSet()
        private val tunTag = allocate("surgebridge-tun")
        private val fakeDns = allocate("surgebridge-fakeip")
        private val localDns = allocate("surgebridge-local-dns")
        private val upstreamTags = mutableListOf<String>()
        private var bootstrapDns: String = localDns
        private val realDnsRules = mutableListOf<JsonObject>()
        private val dnsServers = mutableListOf<JsonObject>()

        private fun allocate(base: String): String {
            var name = base
            var index = 0
            while (!allocated.add(name)) name = "$base-${++index}"
            return name
        }
        private fun issue(code: String, message: String, location: SourceLocation = SourceLocation(), severity: Severity = Severity.ERROR) {
            diagnostics.add(Diagnostic(code, message, severity, location))
        }
        private fun warn(code: String, message: String, location: SourceLocation = SourceLocation()) = issue(code, message, location, Severity.WARNING)

        fun compile(): CompileResult {
            diagnostics.addAll(CapabilityRegistry.validate(profile))
            validateReferences()
            profile.general["test-timeout"]?.let { testTimeout(it, SourceLocation("General")) }
            profile.general["proxy-test-url"]?.let { validateHttpUrl(it, SourceLocation("General")) }
            profile.general["internet-test-url"]?.let { validateHttpUrl(it, SourceLocation("General")) }
            buildDns()
            val outbounds = mutableListOf<JsonObject>(obj("type" to "direct", "tag" to "DIRECT"), obj("type" to "block", "tag" to "REJECT"))
            for (proxy in profile.proxies) outbounds.add(compileProxy(proxy))
            for (group in profile.groups) outbounds.add(compileGroup(group))
            val rules = mutableListOf<JsonObject>()
            // DNS is infrastructure: it must be consumed locally before app routing to retain domain metadata.
            rules.add(obj("port" to listOf(53), "action" to "hijack-dns"))
            rules.add(withAction(obj("clash_mode" to RoutingMode.DIRECT.nativeName), "DIRECT"))
            attributions[rules.lastIndex] = RuleAttribution("全局直连", "DIRECT")
            val globalTargets = profile.globalProxyTargets()
            if (overrides.mode == RoutingMode.GLOBAL && overrides.globalTarget !in globalTargets) {
                issue("GLOBAL_TARGET_REQUIRED", "Global mode needs a proxy or a proxy-only group")
            }
            if (globalTargets.isNotEmpty()) {
                val selector = profile.globalSelectorTag()
                outbounds.add(obj("type" to "selector", "tag" to selector, "outbounds" to globalTargets,
                    "default" to (overrides.globalTarget?.takeIf { it in globalTargets } ?: globalTargets.first())))
                rules.add(withAction(obj("clash_mode" to RoutingMode.GLOBAL.nativeName), selector))
                attributions[rules.lastIndex] = RuleAttribution("全局代理", selector, hidePolicy = true)
            }
            for (app in overrides.apps) {
                if (!Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+").matches(app.packageName)) issue("INVALID_PACKAGE", "Invalid Android package name: ${app.packageName}")
                checkTarget(app.policy, SourceLocation("app:${app.packageName}"))
                rules.add(withAction(obj("package_name" to listOf(app.packageName)), app.policy))
                attributions[rules.lastIndex] = RuleAttribution("App · ${app.packageName}", app.policy)
            }
            overrides.apps.groupBy { it.packageName }.filterValues { it.size > 1 }.keys.forEach { issue("DUPLICATE_APP", "Multiple overrides for package $it") }
            val domainKeys = mutableSetOf<Pair<String, Boolean>>()
            for (rule in overrides.domains) {
                val location = SourceLocation("Tern")
                if (RuleHosts.normalize(rule.host) != rule.host || rule.suffix && rule.host !in RuleHosts.scopes(rule.host)) {
                    issue("INVALID_DOMAIN_OVERRIDE", "Invalid custom domain scope", location)
                    continue
                }
                if (!domainKeys.add(rule.host to rule.suffix)) issue("DUPLICATE_DOMAIN", "Duplicate custom domain rule for ${rule.host}", location)
                checkTarget(rule.policy, location)
                val type = if (rule.suffix) "DOMAIN-SUFFIX" else "DOMAIN"
                val field = if (rule.suffix) "domain_suffix" else "domain"
                rules.add(withAction(obj(field to listOf(rule.host)), rule.policy))
                attributions[rules.lastIndex] = RuleAttribution("自定义 · $type,${rule.host}", rule.policy)
            }
            appendProfileRules(rules)
            val ruleSets = countries.map { country -> obj("type" to "local", "tag" to "geoip-$country", "format" to "binary", "path" to "geoip/geoip-$country.srs") }
            val dnsRules = mutableListOf<JsonObject>()
            // Only queries from the TUN get fake addresses. Internal endpoint / routing resolution uses real servers.
            dnsRules.add(obj("inbound" to listOf(tunTag), "query_type" to listOf("A", "AAAA"), "action" to "route", "server" to fakeDns))
            dnsRules.addAll(realDnsRules)
            if (upstreamTags.size > 1) {
                for ((index, server) in upstreamTags.withIndex()) {
                    val response = "upstream-response-$index"
                    dnsRules.add(obj("action" to "evaluate", "server" to server, "tag" to response, "speculative" to (index > 0)))
                    dnsRules.add(obj("match_response" to response, "response_rcode" to "NOERROR", "action" to "respond", "race" to true))
                }
            }
            val root = obj(
                "log" to obj("level" to logLevel(), "timestamp" to true),
                "dns" to obj("servers" to dnsServers, "rules" to dnsRules, "final" to upstreamTags.first(), "reverse_mapping" to true),
                "inbounds" to listOf(obj("type" to "tun", "tag" to tunTag, "address" to listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"), "mtu" to 1500, "auto_route" to true, "strict_route" to true, "stack" to "mixed")),
                "outbounds" to outbounds,
                "route" to obj("rules" to rules, "rule_set" to ruleSets, "auto_detect_interface" to true, "find_process" to true, "default_domain_resolver" to upstreamTags.first()),
                "experimental" to obj("cache_file" to obj("enabled" to true, "path" to "cache.db", "store_fakeip" to true),
                    "clash_api" to obj("default_mode" to overrides.mode.nativeName))
            )
            // No implicit final route: an explicit FINAL rule is required and emitted as a terminal rule.
            return CompileResult(if (diagnostics.any { it.severity == Severity.ERROR }) null else GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root), diagnostics.distinct(), sources, attributions)
        }

        private class DomainBatch(val suffix: Boolean, val policy: String, val modifiers: List<String>) {
            val entries = linkedMapOf<String, IndexedValue<RuleAttribution>>()
        }

        private fun appendProfileRules(rules: MutableList<JsonObject>) {
            var pending: DomainBatch? = null
            fun flushDomains() {
                val batch = pending ?: return
                pending = null
                val field = if (batch.suffix) "domain_suffix" else "domain"
                rules.add(withAction(obj(field to batch.entries.keys), batch.policy))
                val first = batch.entries.values.first().value
                sources[rules.lastIndex.toString()] = checkNotNull(first.location)
                attributions[rules.lastIndex] = if (batch.entries.size == 1) first else RuleAttribution(
                    if (batch.suffix) "DOMAIN-SUFFIX" else "DOMAIN", batch.policy,
                    domains = batch.entries, matchSuffix = batch.suffix
                )
            }

            var resolved = false
            val addressConditions = setOf("IP-CIDR", "IP-CIDR6", "GEOIP")
            for (rule in profile.rules) {
                if (contains(rule.condition, setOf("PROCESS-NAME", "USER-AGENT", "URL-REGEX"))) {
                    flushDomains()
                    warn("INACTIVE_PLATFORM_RULE", "Rule requires manual Android App binding or unsupported HTTP inspection; it is not active.", rule.location)
                    continue
                }
                rule.options.filter { it != "no-resolve" }.forEach { issue("UNSUPPORTED_RULE_OPTION", "Unsupported rule option: $it", rule.location) }
                if (!resolved && "no-resolve" !in rule.options && contains(rule.condition, addressConditions)) {
                    val guard = evaluation(rule.condition, location = rule.location).needsResolution
                    if (guard != Never) {
                        flushDomains()
                        // Only an unconditional lookup guarantees addresses on every path
                        // reaching a later rule. Terminal actions never rewrite the destination.
                        resolved = guard == Always
                        val resolve = guard.json()
                        // Do not name a server: internal resolution must honor [Host] DNS mappings.
                        resolve.addProperty("action", "resolve")
                        rules.add(resolve)
                        sources[(rules.size - 1).toString()] = rule.location
                    }
                }
                // Entries of a top-level rule set share one resolution guard and policy.
                fun emitTerminal(c: Condition) {
                    if (c.expandedSet) {
                        c.children.forEach(::emitTerminal)
                        return
                    }
                    val location = c.source ?: rule.location
                    val modifiers = (rule.options + if (rule.condition.noResolve || c.noResolve) listOf("no-resolve") else emptyList()).distinct()
                    val description = (listOf(c.expression()) + modifiers).joinToString(",")
                    val entry = RuleAttribution(description, rule.policy, location)
                    if (c.type == "DOMAIN" || c.type == "DOMAIN-SUFFIX") {
                        val suffix = c.type == "DOMAIN-SUFFIX"
                        val batch = pending
                        if (batch == null || batch.suffix != suffix || batch.policy != rule.policy || batch.modifiers != modifiers) {
                            flushDomains()
                            pending = DomainBatch(suffix, rule.policy, modifiers)
                        }
                        val host = domain(if (suffix) c.value.removePrefix(".") else c.value, location)
                        val entries = checkNotNull(pending).entries
                        entries.putIfAbsent(host, IndexedValue(entries.size, entry))
                        return
                    }
                    flushDomains()
                    val matcher = condition(c, location) ?: return
                    // libbox discovers its mode names from matchers.
                    if (c.type == "FINAL") matcher.addProperty("clash_mode", RoutingMode.RULE_BASED.nativeName)
                    rules.add(withAction(matcher, rule.policy))
                    sources[rules.lastIndex.toString()] = location
                    attributions[rules.lastIndex] = entry
                }
                emitTerminal(rule.condition)
            }
            flushDomains()
        }

        private fun validateReferences() {
            val declared = profile.proxies.map { it.name to it.location } + profile.groups.map { it.name to it.location }
            val seen = mutableSetOf("DIRECT", "REJECT")
            for ((name, location) in declared) {
                if (name.isBlank()) issue("EMPTY_NAME", "Policy name must not be empty", location)
                if (!seen.add(name)) issue("DUPLICATE_POLICY", "Policy name is duplicate or reserved: $name", location)
            }
            for (rule in profile.rules) checkTarget(rule.policy, rule.location)
            for (group in profile.groups) {
                if (group.members.isEmpty()) issue("EMPTY_GROUP", "Policy group ${group.name} has no members", group.location)
                group.members.forEach { checkTarget(it, group.location) }
            }
            val groups = profile.groups.associateBy { it.name }
            val visiting = mutableSetOf<String>()
            val visited = mutableSetOf<String>()
            fun visit(name: String) {
                if (name in visited) return
                val group = groups[name] ?: return
                if (visiting.size >= 64) { issue("GROUP_DEPTH", "Policy group nesting exceeds 64 levels", group.location); return }
                if (!visiting.add(name)) { issue("GROUP_CYCLE", "Policy group cycle at $name", group.location); return }
                group.members.forEach { visit(it) }
                visiting.remove(name); visited.add(name)
            }
            groups.keys.forEach { visit(it) }
            if (profile.rules.count { it.condition.type == "FINAL" } != 1) issue("FINAL_REQUIRED", "Exactly one explicit FINAL rule is required")
            val finalIndex = profile.rules.indexOfFirst { it.condition.type == "FINAL" }
            if (finalIndex >= 0 && finalIndex != profile.rules.lastIndex) issue("FINAL_POSITION", "FINAL must be the last rule", profile.rules[finalIndex].location)
            for ((groupName, member) in overrides.selections) {
                val group = groups[groupName]
                if (group == null || member !in group.members) issue("STALE_SELECTION", "Saved selection for $groupName no longer names a group member")
                if (group != null && group.type != "select") issue("AUTOMATIC_GROUP_OVERRIDE", "Manual persisted selections are supported only for select groups: $groupName")
            }
            overrides.credentials.keys.filter { name -> profile.proxies.none { it.name == name } }.forEach { issue("STALE_CREDENTIAL", "Credential override refers to removed policy: $it") }
        }
        private fun checkTarget(name: String, location: SourceLocation) {
            if (name !in names) issue("UNKNOWN_POLICY", "Unknown policy reference: $name", location)
        }
        private fun logLevel(): String = when (profile.general["loglevel"]) {
            null, "notify", "info" -> "info"
            "verbose", "debug" -> "debug"
            "warning", "warn" -> "warn"
            "error" -> "error"
            else -> { issue("LOG_LEVEL", "Unsupported loglevel"); "info" }
        }

        private fun compileProxy(proxy: Proxy): JsonObject {
            val credentialOverrides = overrides.credentials[proxy.name].orEmpty()
            credentialOverrides.keys.filter { it !in setOf("username", "password") }.forEach { issue("INVALID_CREDENTIAL_OVERRIDE", "Only username/password may be overridden", proxy.location) }
            val options = proxy.options + credentialOverrides
            val supported = proxyOptions(proxy.protocol)
            options.keys.filter { it !in supported }.forEach { issue("UNSUPPORTED_PROXY_OPTION", "${proxy.protocol} option '$it' is not supported", proxy.location) }
            if (proxy.server.isBlank() || proxy.server.any { it.isWhitespace() } || proxy.server.contains('/')) issue("INVALID_SERVER", "Proxy server must be a hostname or IP address", proxy.location)
            if (proxy.port !in 1..65535) issue("INVALID_PORT", "Proxy port must be between 1 and 65535", proxy.location)
            val type = when (proxy.protocol) { "ss" -> "shadowsocks"; "socks5" -> "socks"; "https" -> "http"; "http", "vmess", "trojan" -> proxy.protocol; else -> { issue("UNSUPPORTED_PROTOCOL", "Unsupported proxy protocol: ${proxy.protocol}", proxy.location); proxy.protocol } }
            val rawServer = proxy.server.removeSurrounding("[", "]")
            val server = if (literalAddress(rawServer) != null) rawServer else domain(rawServer, proxy.location)
            val result = obj("type" to type, "tag" to proxy.name, "server" to server, "server_port" to proxy.port)
            options["tfo"]?.let { result.addProperty("tcp_fast_open", boolean(it, "tfo", proxy.location)) }
            options["test-url"]?.let { validateHttpUrl(it, proxy.location) }
            options["test-timeout"]?.let { testTimeout(it, proxy.location) }
            fun required(name: String): String {
                val value = options[name].orEmpty()
                if (value.isBlank()) issue("MISSING_CREDENTIAL", "Policy ${proxy.name} requires $name", proxy.location)
                return value
            }
            when (proxy.protocol) {
                "ss" -> {
                    val method = options["encrypt-method"].orEmpty()
                    if (method !in SS_METHODS) issue("UNSUPPORTED_CIPHER", "Unsupported or missing Shadowsocks encrypt-method", proxy.location)
                    val password = if (method == "none") options["password"].orEmpty() else required("password")
                    result.addProperty("method", method); result.addProperty("password", password)
                    if (method.startsWith("2022-")) {
                        val expected = if (method == "2022-blake3-aes-128-gcm") 16 else 32
                        if (password.split(':').any { try { Base64.getDecoder().decode(it).size != expected } catch (_: IllegalArgumentException) { true } }) issue("INVALID_SS2022_KEY", "SS2022 key must be Base64 with the cipher's exact key length", proxy.location)
                    }
                    if (!boolean(options["udp-relay"] ?: "false", "udp-relay", proxy.location)) result.addProperty("network", "tcp")
                    options["obfs"]?.let { mode ->
                        if (mode !in setOf("http", "tls")) issue("UNSUPPORTED_OBFS", "Only http and tls simple-obfs are supported", proxy.location)
                        val parts = mutableListOf("obfs=$mode")
                        options["obfs-host"]?.let { parts.add("obfs-host=$it") }
                        options["obfs-uri"]?.let { parts.add("obfs-uri=$it") }
                        if (parts.any { it.contains(';') }) issue("INVALID_OBFS_VALUE", "Obfuscation options must not contain semicolons", proxy.location)
                        result.addProperty("plugin", "obfs-local"); result.addProperty("plugin_opts", parts.joinToString(";"))
                    }
                    if (options["obfs"] == null && (options.containsKey("obfs-host") || options.containsKey("obfs-uri"))) issue("OBFS_REQUIRED", "obfs-host/obfs-uri require obfs", proxy.location)
                }
                "vmess" -> {
                    val uuid = required("username")
                    if (!Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}").matches(uuid)) issue("INVALID_UUID", "VMess username must be a UUID", proxy.location)
                    else try { UUID.fromString(uuid) } catch (_: IllegalArgumentException) { issue("INVALID_UUID", "VMess username must be a UUID", proxy.location) }
                    result.addProperty("uuid", uuid)
                    val security = options["encrypt-method"] ?: "aes-128-gcm"
                    if (security !in setOf("aes-128-gcm", "chacha20-ietf-poly1305")) issue("VMESS_CIPHER", "Unsupported VMess encrypt-method", proxy.location)
                    result.addProperty("security", if (security == "chacha20-ietf-poly1305") "chacha20-poly1305" else security)
                    result.addProperty("alter_id", if (boolean(options["vmess-aead"] ?: "false", "vmess-aead", proxy.location)) 0 else 1)
                    if (boolean(options["tls"] ?: "false", "tls", proxy.location)) result.add("tls", tls(options, proxy.location))
                    else if (options.keys.any { it in setOf("sni", "skip-cert-verify") }) issue("TLS_REQUIRED", "sni/skip-cert-verify require tls=true for VMess", proxy.location)
                    if (boolean(options["ws"] ?: "false", "ws", proxy.location)) {
                        val path = options["ws-path"] ?: "/"
                        if (!path.startsWith('/')) issue("WS_PATH", "WebSocket path must start with /", proxy.location)
                        val headers = JsonObject()
                        options["ws-headers"]?.split('|')?.forEach { entry ->
                            val pair = entry.split(':', limit = 2)
                            if (pair.size != 2 || pair[0].trim().isEmpty() || entry.contains('\r') || entry.contains('\n')) issue("WS_HEADERS", "Invalid WebSocket header", proxy.location)
                            else headers.addProperty(pair[0].trim(), pair[1].trim())
                        }
                        result.add("transport", obj("type" to "ws", "path" to path, "headers" to headers))
                    } else if (options.keys.any { it in setOf("ws-path", "ws-headers") }) issue("WS_REQUIRED", "WebSocket parameters require ws=true", proxy.location)
                }
                "trojan" -> { result.addProperty("password", required("password")); result.add("tls", tls(options, proxy.location)) }
                "http", "https", "socks5" -> {
                    options["username"]?.let { result.addProperty("username", it) }
                    options["password"]?.let { result.addProperty("password", it) }
                    if (options.containsKey("password") && !options.containsKey("username")) issue("AUTH_USERNAME", "Proxy password requires username", proxy.location)
                    if (proxy.protocol == "https") result.add("tls", tls(options, proxy.location))
                    if (proxy.protocol == "socks5") {
                        result.addProperty("version", "5")
                        if (!boolean(options["udp-relay"] ?: "false", "udp-relay", proxy.location)) result.addProperty("network", "tcp")
                    }
                }
            }
            return result
        }
        private fun tls(options: Map<String, String>, location: SourceLocation): JsonObject {
            val result = obj("enabled" to true, "insecure" to boolean(options["skip-cert-verify"] ?: "false", "skip-cert-verify", location))
            options["sni"]?.let { if (it.isBlank()) issue("EMPTY_SNI", "SNI must not be empty", location); result.addProperty("server_name", it) }
            return result
        }

        private fun compileGroup(group: PolicyGroup): JsonObject {
            val allowed = setOf("interval", "tolerance", "timeout", "evaluate-before-use", "no-alert", "url", "policy-path", "update-interval", "include-all-proxies", "include-other-group", "policy-regex-filter")
            group.options.keys.filter { it !in allowed }.forEach { issue("UNSUPPORTED_GROUP_OPTION", "Unsupported group option: $it", group.location) }
            if (group.type !in setOf("select", "fallback", "url-test")) issue("UNSUPPORTED_GROUP", "Unsupported group type: ${group.type}", group.location)
            val result = obj("type" to "selector", "tag" to group.name, "outbounds" to group.members, "interrupt_exist_connections" to false,
                "default" to (overrides.selections[group.name] ?: group.members.firstOrNull().orEmpty()))
            group.options["no-alert"]?.let { boolean(it, "no-alert", group.location) }
            if (group.type == "fallback" || group.type == "url-test") {
                group.options["interval"]?.let { positiveNumber(it, "interval", group.location) }
                group.options["timeout"]?.let { positiveNumber(it, "timeout", group.location) }
                val tolerance = group.options["tolerance"]?.toIntOrNull() ?: if (group.options.containsKey("tolerance")) -1 else 100
                if (tolerance < 0) issue("GROUP_TOLERANCE", "tolerance must be a non-negative integer", group.location)
                if (group.options.containsKey("evaluate-before-use") && boolean(group.options["evaluate-before-use"]!!, "evaluate-before-use", group.location)) issue("EVALUATE_BEFORE_USE_UNSUPPORTED", "Waiting for initial probe completion is not yet supported", group.location)
                warn(if (group.type == "fallback") "FALLBACK_CONTROLLER_REQUIRED" else "URLTEST_CONTROLLER_REQUIRED",
                    "${group.type} is driven by the Android controller. Periodic full-handshake probe scores differ from Surge on-demand two-round HEAD timing; all failed tests retain the first member.", group.location)
            }
            return result
        }

        private fun condition(c: Condition, location: SourceLocation): JsonObject? = when (c.type) {
            "FINAL" -> JsonObject()
            "DOMAIN" -> obj("domain" to listOf(domain(c.value, location)))
            "DOMAIN-SUFFIX" -> obj("domain_suffix" to listOf(domain(c.value.removePrefix("."), location)))
            "DOMAIN-KEYWORD" -> {
                if (c.value.isBlank()) issue("EMPTY_KEYWORD", "Domain keyword cannot be empty", location)
                obj("domain_keyword" to listOf(c.value.toLowerCase(Locale.ROOT)))
            }
            "IP-CIDR", "IP-CIDR6" -> {
                val normalized = normalizeCidr(c.value, c.type == "IP-CIDR6", location)
                obj("ip_cidr" to listOf(normalized))
            }
            "GEOIP" -> {
                val country = c.value.toLowerCase(Locale.ROOT)
                if (!Regex("[a-z]{2}").matches(country)) issue("GEOIP_COUNTRY", "GEOIP requires a two-letter country code", location)
                countries.add(country); obj("rule_set" to listOf("geoip-$country"))
            }
            "DEST-PORT" -> {
                val port = c.value.toIntOrNull()
                if (port == null || port !in 1..65535) { issue("INVALID_RULE_PORT", "DEST-PORT requires a port between 1 and 65535", location); JsonObject() }
                else obj("port" to listOf(port))
            }
            "PROTOCOL" -> {
                val network = c.value.toLowerCase(Locale.ROOT)
                if (network !in setOf("tcp", "udp")) issue("UNSUPPORTED_PROTOCOL_RULE", "Only TCP/UDP protocol conditions are supported", location)
                obj("network" to listOf(network))
            }
            "AND", "OR", "NOT" -> {
                if (c.children.isEmpty() || (c.type == "NOT" && c.children.size != 1)) issue("LOGICAL_ARITY", "Invalid ${c.type} condition", location)
                val result = obj("type" to "logical", "mode" to if (c.type == "AND") "and" else "or", "rules" to c.children.mapNotNull { condition(it, location) })
                if (c.type == "NOT") result.addProperty("invert", true)
                result
            }
            else -> { issue("UNSUPPORTED_CONDITION", "Unresolved or unsupported condition: ${c.type}", location); null }
        }
        private fun withAction(matcher: JsonObject, policy: String): JsonObject {
            matcher.addProperty("action", if (policy == "REJECT") "reject" else "route")
            if (policy != "REJECT") matcher.addProperty("outbound", policy)
            return matcher
        }

        private fun buildDns() {
            dnsServers.add(obj("type" to "local", "tag" to localDns))
            val plain = (profile.general["dns-server"] ?: "system").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (plain.isEmpty()) issue("EMPTY_DNS", "At least one DNS server is required")
            val plainTags = mutableListOf<String>()
            for ((index, address) in plain.withIndex()) {
                val tag = allocate("surgebridge-dns-$index")
                dnsServers.add(dnsServer(address, tag, SourceLocation("General")))
                plainTags.add(tag)
            }
            bootstrapDns = plainTags.firstOrNull() ?: localDns
            val encrypted = profile.general["encrypted-dns-server"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (profile.general.containsKey("encrypted-dns-server") && encrypted.isEmpty()) issue("EMPTY_DNS", "encrypted-dns-server cannot be empty")
            if (encrypted.isEmpty()) upstreamTags.addAll(plainTags)
            else {
                for ((index, address) in encrypted.withIndex()) {
                    if (!address.startsWith("https://")) issue("ENCRYPTED_DNS_PROTOCOL", "encrypted-dns-server requires HTTPS endpoints")
                    val tag = allocate("surgebridge-encrypted-dns-$index")
                    dnsServers.add(dnsServer(address, tag, SourceLocation("General")))
                    upstreamTags.add(tag)
                }
                warn("ENCRYPTED_DNS_ADAPTED", "Encrypted DNS servers are used for queries; the first plain DNS server bootstraps their hostnames. Plain fallback after encrypted DNS failure is not enabled.")
            }
            if (upstreamTags.isEmpty()) upstreamTags.add(localDns)
            dnsServers.add(obj("type" to "fakeip", "tag" to fakeDns, "inet4_range" to "198.18.0.0/15", "inet6_range" to "2001:2::/48"))
            for ((index, host) in profile.hosts.withIndex()) {
                val mapping = host.values
                if (mapping.isEmpty()) { issue("EMPTY_HOST", "Host mapping cannot be empty", host.location); continue }
                if (mapping.size == 1 && mapping[0].startsWith("server:")) {
                    val address = mapping[0].removePrefix("server:")
                    val tag = allocate("surgebridge-host-dns-$index")
                    dnsServers.add(dnsServer(if (address == "syslib") "system" else address, tag, host.location))
                    val rule = dnsPattern(host.pattern, host.location)
                    rule.addProperty("action", "route"); rule.addProperty("server", tag)
                    realDnsRules.add(rule)
                } else {
                    if (mapping.any { literalAddress(it) == null }) issue("INVALID_HOST_ADDRESS", "Static Host values must be IP literals", host.location)
                    if (host.pattern.contains('*') || host.pattern.contains('?')) {
                        issue("WILDCARD_STATIC_HOST_UNSUPPORTED", "Wildcard static address mappings are not yet supported; use exact host names", host.location)
                        continue
                    }
                    val name = domain(host.pattern, host.location)
                    val tag = allocate("surgebridge-host-$index")
                    dnsServers.add(obj("type" to "hosts", "tag" to tag, "predefined" to obj(name to mapping)))
                    realDnsRules.add(obj("domain" to listOf(name), "action" to "route", "server" to tag))
                }
            }
        }
        private fun dnsPattern(pattern: String, location: SourceLocation): JsonObject {
            if (pattern.startsWith("*.") && pattern.drop(2).none { it == '*' || it == '?' }) {
                // Surge's wildcard does not match the bare apex.
                val suffix = domain(pattern.drop(2), location)
                return obj("domain_regex" to listOf("^.+\\.${Regex.escape(suffix)}$"))
            }
            if (pattern.contains('*') || pattern.contains('?')) { issue("HOST_PATTERN_UNSUPPORTED", "Only exact and *.suffix DNS server mappings are supported", location); return JsonObject() }
            return obj("domain" to listOf(domain(pattern, location)))
        }
        private fun dnsServer(address: String, tag: String, location: SourceLocation): JsonObject {
            if (address == "system" || address == "syslib") return obj("type" to "local", "tag" to tag)
            val literal = literalAddress(address.removeSurrounding("[", "]"))
            if (literal != null) return obj("type" to "udp", "tag" to tag, "server" to address.removeSurrounding("[", "]"), "server_port" to 53)
            try {
                val uri = URI(address)
                if (uri.scheme !in setOf("https", "tls", "tcp", "udp") || uri.host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null) throw IllegalArgumentException()
                val result = obj("type" to uri.scheme, "tag" to tag, "server" to uri.host.removeSurrounding("[", "]"), "server_port" to if (uri.port != -1) uri.port else when (uri.scheme) { "https" -> 443; "tls" -> 853; else -> 53 }, "domain_resolver" to bootstrapDns)
                if (uri.scheme == "https") result.addProperty("path", (uri.rawPath.takeIf { !it.isNullOrEmpty() } ?: "/dns-query") + (uri.rawQuery?.let { "?$it" } ?: ""))
                if (uri.scheme == "https" || uri.scheme == "tls") result.add("tls", obj("enabled" to true, "server_name" to uri.host, "insecure" to false))
                if (uri.scheme != "https" && (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null)) throw IllegalArgumentException()
                if (uri.port != -1 && uri.port !in 1..65535) throw IllegalArgumentException()
                return result
            } catch (_: Exception) {
                issue("INVALID_DNS_SERVER", "Unsupported or malformed DNS server address", location)
                return obj("type" to "local", "tag" to tag)
            }
        }

        private fun domain(value: String, location: SourceLocation): String {
            val normalized = value.trimEnd('.').toLowerCase(Locale.ROOT)
            return try {
                require(normalized.isNotEmpty() && normalized.none { it.isWhitespace() || it == '/' || it == '*' || it == '?' })
                IDN.toASCII(normalized, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT)
            } catch (_: IllegalArgumentException) { issue("INVALID_DOMAIN", "Invalid domain condition", location); normalized }
        }
        private fun normalizeCidr(value: String, ipv6: Boolean, location: SourceLocation): String {
            val parts = value.split('/')
            val addr = parts.firstOrNull()?.let { literalAddress(it) }
            val prefix = parts.getOrNull(1)?.toIntOrNull()
            val width = if (ipv6) 128 else 32
            if (parts.size != 2 || addr == null || prefix == null || prefix !in 0..width || addr.size * 8 != width) {
                issue("INVALID_CIDR", "Invalid ${if (ipv6) "IPv6" else "IPv4"} CIDR", location)
                return value
            }
            val network = addr.copyOf()
            for (index in network.indices) {
                val keep = (prefix - index * 8).coerceIn(0, 8)
                network[index] = (network[index].toInt() and (0xff shl (8 - keep))).toByte()
            }
            val normalized = InetAddress.getByAddress(network).hostAddress + "/$prefix"
            if (!network.contentEquals(addr)) warn("CIDR_NORMALIZED", "CIDR host bits were normalized to $normalized", location)
            return normalized
        }
        private fun boolean(value: String, key: String, location: SourceLocation): Boolean = when (value.toLowerCase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            else -> { issue("INVALID_BOOLEAN", "$key must be true or false", location); false }
        }
        private fun positiveNumber(value: String, key: String, location: SourceLocation): Double {
            val parsed = value.toDoubleOrNull()
            if (parsed == null || !parsed.isFinite() || parsed <= 0 || parsed > 86400000) { issue("INVALID_DURATION", "$key must be a positive number of seconds", location); return 1.0 }
            return parsed
        }
        private fun testTimeout(value: String, location: SourceLocation) {
            if (positiveNumber(value, "test-timeout", location) > 60) issue("TEST_TIMEOUT_LIMIT", "test-timeout cannot exceed 60 seconds", location)
        }
        private fun validateHttpUrl(value: String, location: SourceLocation) {
            try { val uri = URI(value); require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) }
            catch (_: Exception) { issue("INVALID_TEST_URL", "Test URL must be an HTTP(S) URL", location) }
        }

        /** Derive when evaluating a logical expression needs DNS, respecting its left-to-right short circuit. */
        private fun evaluation(c: Condition, suppressResolution: Boolean = false, location: SourceLocation = SourceLocation()): Evaluation {
            val noResolve = suppressResolution || c.noResolve
            if (!noResolve && c.type in setOf("IP-CIDR", "IP-CIDR6", "GEOIP")) return Evaluation(Always, Never, Never)
            if (c.type == "NOT" && c.children.size == 1) {
                val child = evaluation(c.children[0], noResolve, location); return Evaluation(child.needsResolution, child.knownFalse, child.knownTrue)
            }
            if (c.type == "AND" || c.type == "OR") {
                val isAnd = c.type == "AND"
                var continuing: Guard = Always
                var stopped: Guard = Never
                var needed: Guard = Never
                for (child in c.children) {
                    val state = evaluation(child, noResolve, location)
                    needed = or(needed, and(continuing, state.needsResolution))
                    stopped = or(stopped, and(continuing, if (isAnd) state.knownFalse else state.knownTrue))
                    continuing = and(continuing, if (isAnd) state.knownTrue else state.knownFalse)
                }
                return if (isAnd) Evaluation(needed, continuing, stopped) else Evaluation(needed, stopped, continuing)
            }
            if (c.type == "FINAL") return Evaluation(Never, Always, Never)
            val json = condition(c, location) ?: return Evaluation(Never, Never, Always)
            val atom = Atom(json)
            return Evaluation(Never, atom, Not(atom))
        }
    }

    companion object {
        val SS_METHODS = setOf("none", "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305", "aes-128-ctr", "aes-192-ctr", "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb", "rc4-md5", "chacha20-ietf", "xchacha20", "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305")
        fun proxyOptions(protocol: String): Set<String> {
            val common = setOf("tfo", "test-url", "test-timeout")
            return common + when (protocol) {
                "ss" -> setOf("encrypt-method", "password", "udp-relay", "obfs", "obfs-host", "obfs-uri")
                "vmess" -> setOf("username", "encrypt-method", "vmess-aead", "tls", "sni", "skip-cert-verify", "ws", "ws-path", "ws-headers")
                "trojan" -> setOf("password", "sni", "skip-cert-verify")
                "https" -> setOf("username", "password", "sni", "skip-cert-verify")
                "http" -> setOf("username", "password")
                "socks5" -> setOf("username", "password", "udp-relay")
                else -> emptySet()
            }
        }
        fun requiredGeoIpFiles(profile: Profile): Set<String> {
            fun find(c: Condition): List<String> = (if (c.type == "GEOIP") listOf("geoip/geoip-${c.value.toLowerCase(Locale.ROOT)}.srs") else emptyList()) + c.children.flatMap { find(it) }
            return profile.rules.flatMap { find(it.condition) }.toSet()
        }
    }
}

/** Testable policy decision, separated from the Android probe scheduler and native outbound dialer. */
object GroupProbeController {
    fun choose(group: PolicyGroup, latenciesMs: Map<String, Long?>, current: String? = null): String {
        require(group.members.isNotEmpty()) { "Cannot choose from an empty group" }
        val timeout = group.options["timeout"]?.toDoubleOrNull()?.times(1000)
        val eligible = group.members.filter { member -> latenciesMs[member]?.let { it >= 0 && (timeout == null || it < timeout) } == true }
        if (group.type == "fallback") return eligible.firstOrNull() ?: group.members.first()
        if (group.type == "select") return current?.takeIf { it in group.members } ?: group.members.first()
        require(group.type == "url-test") { "Unsupported group type" }
        if (eligible.isEmpty()) return group.members.first()
        val fastest = eligible.minBy { latenciesMs[it]!! } ?: return group.members.first()
        val tolerance = group.options["tolerance"]?.toLongOrNull() ?: 100L
        if (current != null && current in eligible && latenciesMs[current]!! - latenciesMs[fastest]!! <= tolerance) return current
        return fastest
    }
}

private fun contains(condition: Condition, types: Set<String>): Boolean = condition.type in types || condition.children.any { contains(it, types) }

/** Never call InetAddress.getByName on anything that could be a host name. */
private fun literalAddress(value: String): ByteArray? {
    if (value.contains(':')) {
        if (!Regex("[0-9a-fA-F:]+(?:\\.[0-9.]+)?").matches(value)) return null
        return try { InetAddress.getByName(value).address.takeIf { it.size == 16 } } catch (_: Exception) { null }
    }
    val parts = value.split('.')
    if (parts.size != 4) return null
    val values = parts.map { if (!Regex("[0-9]{1,3}").matches(it)) return null else it.toInt() }
    if (values.any { it !in 0..255 }) return null
    return values.map { it.toByte() }.toByteArray()
}

private data class Evaluation(val needsResolution: Guard, val knownTrue: Guard, val knownFalse: Guard)
private sealed class Guard { abstract fun json(): JsonObject }
private object Always : Guard() { override fun json() = JsonObject() }
private object Never : Guard() { override fun json() = obj("type" to "logical", "mode" to "or", "rules" to emptyList<JsonObject>()) }
private data class Atom(val value: JsonObject) : Guard() { override fun json(): JsonObject = value.deepCopy() }
private data class Not(val child: Guard) : Guard() { override fun json() = obj("type" to "logical", "mode" to "or", "rules" to listOf(child.json()), "invert" to true) }
private data class Both(val left: Guard, val right: Guard) : Guard() { override fun json() = obj("type" to "logical", "mode" to "and", "rules" to listOf(left.json(), right.json())) }
private data class Either(val left: Guard, val right: Guard) : Guard() { override fun json() = obj("type" to "logical", "mode" to "or", "rules" to listOf(left.json(), right.json())) }
private fun and(a: Guard, b: Guard): Guard = when { a == Never || b == Never -> Never; a == Always -> b; b == Always -> a; a == b -> a; else -> Both(a, b) }
private fun or(a: Guard, b: Guard): Guard = when { a == Always || b == Always -> Always; a == Never -> b; b == Never -> a; a == b -> a; else -> Either(a, b) }
private fun obj(vararg fields: Pair<String, Any?>): JsonObject = JsonObject().apply { fields.forEach { (key, value) -> if (value != null) add(key, jsonValue(value)) } }
private fun jsonValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull.INSTANCE
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Iterable<*> -> JsonArray().apply { value.forEach { add(jsonValue(it)) } }
    else -> throw IllegalArgumentException("Unsupported JSON type")
}
