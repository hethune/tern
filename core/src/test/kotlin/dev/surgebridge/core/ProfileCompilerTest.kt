package dev.surgebridge.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class ProfileCompilerTest {
    private val ss = Proxy("任意 节点", "ss", "proxy.example", 8388, mapOf("encrypt-method" to "chacha20-ietf-poly1305", "password" to "synthetic-test-secret"))
    private fun compile(text: String, overrides: RuntimeOverrides = RuntimeOverrides()): CompileResult {
        val parsed = ProfileParser().parse(text.trimIndent())
        assertFalse(parsed.diagnostics.toString(), parsed.hasErrors)
        return ProfileCompiler().compile(parsed.profile, overrides)
    }
    private fun profile(vararg rules: Rule) = Profile(proxies = listOf(ss), rules = rules.toList() + Rule(Condition("FINAL"), "DIRECT"))
    private fun json(result: CompileResult): JsonObject { assertTrue(result.diagnostics.toString(), result.canActivate); return JsonParser().parse(result.json).asJsonObject }
    /** These cases exercise the effective order when the profile is in Rule mode. */
    private fun routeRules(root: JsonObject) = root.getAsJsonObject("route").getAsJsonArray("rules").map { it.asJsonObject }
        .filter { it["clash_mode"]?.asString in setOf(null, RoutingMode.RULE_BASED.nativeName) }

    @Test fun arbitraryNamesAndAppOverridesDoNotDependOnExample() {
        val result = compile("""
            [Proxy]
            東京 二 = ss, proxy.example, 8388, encrypt-method=aes-128-gcm, password=synthetic
            [Proxy Group]
            Everything = select, 東京 二, DIRECT
            [Rule]
            DOMAIN,example.org,REJECT
            FINAL,Everything
        """, RuntimeOverrides(apps = listOf(AppOverride("org.example.browser", "DIRECT"))))
        val rules = routeRules(json(result))
        assertEquals("hijack-dns", rules[0]["action"].asString)
        assertEquals("org.example.browser", rules[1].getAsJsonArray("package_name")[0].asString)
        assertEquals("DIRECT", rules[1]["outbound"].asString)
        assertEquals("reject", rules[2]["action"].asString)
        assertEquals("Everything", rules.last()["outbound"].asString)
    }

    @Test fun defaultDialResolverNamesARealUpstream() {
        val root = json(ProfileCompiler().compile(profile()))
        val tag = root.getAsJsonObject("route")["default_domain_resolver"].asString
        assertTrue(root.getAsJsonObject("dns").getAsJsonArray("servers").any {
            it.asJsonObject["tag"].asString == tag && it.asJsonObject["type"].asString != "fakeip"
        })
    }

    @Test fun duplicateRulesRemainInOrder() {
        val result = ProfileCompiler().compile(profile(Rule(Condition("DOMAIN", "EXAMPLE.org."), ss.name), Rule(Condition("DOMAIN", "example.org"), "REJECT")))
        val rules = routeRules(json(result))
        assertEquals("example.org", rules[1].getAsJsonArray("domain")[0].asString)
        assertEquals(ss.name, rules[1]["outbound"].asString)
        assertEquals("reject", rules[2]["action"].asString)
    }

    @Test fun resolvesOnlyAtFirstIpRuleThatNeedsIt() {
        val result = ProfileCompiler().compile(profile(
            Rule(Condition("DOMAIN-SUFFIX", "example.org"), ss.name),
            Rule(Condition("IP-CIDR", "10.1.2.123/24"), "DIRECT", listOf("no-resolve")),
            Rule(Condition("IP-CIDR", "192.168.0.0/16"), "DIRECT")
        ))
        val rules = routeRules(json(result))
        assertEquals("route", rules[1]["action"].asString)
        assertEquals("10.1.2.0/24", rules[2].getAsJsonArray("ip_cidr")[0].asString)
        assertEquals("resolve", rules[3]["action"].asString)
        assertEquals("192.168.0.0/16", rules[4].getAsJsonArray("ip_cidr")[0].asString)
        assertTrue(result.diagnostics.any { it.code == "CIDR_NORMALIZED" })
    }

    @Test fun conditionalLookupCannotSuppressTheFirstUnconditionalLookup() {
        val guarded = Condition("AND", children = listOf(Condition("DOMAIN", "local.example"), Condition("IP-CIDR", "10.0.0.0/8")))
        val result = ProfileCompiler().compile(profile(
            Rule(guarded, "DIRECT"),
            Rule(Condition("GEOIP", "CN"), "DIRECT", listOf("no-resolve")),
            Rule(Condition("IP-CIDR", "192.0.2.0/24"), "DIRECT"),
            Rule(Condition("GEOIP", "US"), ss.name),
            Rule(guarded, "REJECT"),
            Rule(Condition("IP-CIDR6", "2001:db8::/32"), ss.name)
        ))
        val rules = routeRules(json(result))
        val lookups = rules.withIndex().filter { it.value["action"].asString == "resolve" }
        assertEquals(listOf(1, 4), lookups.map { it.index })
        assertTrue(lookups.first().value.has("domain"))
        assertEquals(setOf("action"), lookups.last().value.keySet())
    }

    @Test fun logicalDnsGuardPreservesShortCircuit() {
        val expression = Condition("OR", children = listOf(Condition("DOMAIN", "local.example"), Condition("IP-CIDR", "10.0.0.0/8")))
        val rules = routeRules(json(ProfileCompiler().compile(profile(Rule(expression, ss.name)))))
        val resolve = rules[1]
        assertEquals("resolve", resolve["action"].asString)
        assertTrue(resolve["invert"].asBoolean)
        assertEquals("local.example", resolve.getAsJsonArray("rules")[0].asJsonObject.getAsJsonArray("domain")[0].asString)
        assertEquals("or", rules[2]["mode"].asString)
    }

    @Test fun embeddedNoResolveDoesNotTriggerLookup() {
        val expression = Condition("OR", children = listOf(Condition("DOMAIN", "example.org"), Condition("IP-CIDR", "10.0.0.0/8", noResolve = true)))
        val rules = routeRules(json(ProfileCompiler().compile(profile(Rule(expression, "DIRECT")))))
        assertFalse(rules.any { it["action"].asString == "resolve" })
    }

    @Test fun nestedNoResolveIsInherited() {
        val expression = Condition("OR", children = listOf(Condition("IP-CIDR", "10.0.0.0/8")), noResolve = true)
        val rules = routeRules(json(ProfileCompiler().compile(profile(Rule(expression, "DIRECT")))))
        assertFalse(rules.any { it["action"].asString == "resolve" })
    }

    @Test fun explicitProtocolDefaultsAvoidSilentUdpAndAeadChanges() {
        val vmess = Proxy("vm", "vmess", "vm.example", 443, mapOf("username" to "12345678-1234-1234-1234-123456789abc"))
        val p = profile().copy(proxies = listOf(ss, vmess))
        val outbounds = json(ProfileCompiler().compile(p)).getAsJsonArray("outbounds").map { it.asJsonObject }
        assertEquals("tcp", outbounds.first { it["tag"].asString == ss.name }["network"].asString)
        assertEquals(1, outbounds.first { it["tag"].asString == "vm" }["alter_id"].asInt)
        assertEquals("aes-128-gcm", outbounds.first { it["tag"].asString == "vm" }["security"].asString)
    }

    @Test fun allSupportedProxyFamiliesGenerateNativeTypes() {
        val proxies = listOf(ss,
            Proxy("http", "http", "proxy.example", 8080),
            Proxy("https", "https", "proxy.example", 443, mapOf("sni" to "secure.example")),
            Proxy("sock", "socks5", "127.0.0.1", 1080, mapOf("udp-relay" to "true")),
            Proxy("trojan", "trojan", "proxy.example", 443, mapOf("password" to "synthetic")),
            Proxy("vmess", "vmess", "proxy.example", 443, mapOf("username" to "12345678-1234-1234-1234-123456789abc", "tls" to "true", "vmess-aead" to "true", "ws" to "true", "ws-path" to "/ws", "ws-headers" to "Host:edge.example|X-Test:demo")))
        val out = json(ProfileCompiler().compile(profile().copy(proxies = proxies))).getAsJsonArray("outbounds").map { it.asJsonObject }.associateBy { it["tag"].asString }
        assertEquals("http", out["https"]!!["type"].asString)
        assertEquals("secure.example", out["https"]!!.getAsJsonObject("tls")["server_name"].asString)
        assertFalse(out["sock"]!!.has("network"))
        assertEquals("edge.example", out["vmess"]!!.getAsJsonObject("transport").getAsJsonObject("headers")["Host"].asString)
    }

    @Test fun missingCredentialsBlockActivationButOverridesCanRepair() {
        val p = profile().copy(proxies = listOf(ss.copy(options = ss.options - "password")))
        assertFalse(ProfileCompiler().compile(p).canActivate)
        assertTrue(ProfileCompiler().compile(p, RuntimeOverrides(credentials = mapOf(ss.name to mapOf("password" to "replacement")))).canActivate)
    }

    @Test fun unknownCredentialFieldsCannotChangeNodeRouting() {
        val result = ProfileCompiler().compile(profile(), RuntimeOverrides(credentials = mapOf(ss.name to mapOf("underlying-proxy" to "DIRECT"))))
        assertFalse(result.canActivate)
        assertTrue(result.diagnostics.any { it.code == "INVALID_CREDENTIAL_OVERRIDE" })
    }

    @Test fun invalidProxyFieldsAndSs2022KeyFailClosed() {
        val invalid = ss.copy(options = mapOf("password" to "not-a-key", "encrypt-method" to "2022-blake3-aes-128-gcm", "underlying-proxy" to "DIRECT"))
        val result = ProfileCompiler().compile(profile().copy(proxies = listOf(invalid)))
        assertFalse(result.canActivate)
        assertTrue(result.diagnostics.any { it.code == "INVALID_SS2022_KEY" })
        assertTrue(result.diagnostics.any { it.code == "UNSUPPORTED_PROXY_OPTION" })
        assertNull(result.json)
    }

    @Test fun missingFinalAndCyclesNeverProduceRunnableConfig() {
        assertFalse(ProfileCompiler().compile(Profile()).canActivate)
        val cycle = profile().copy(groups = listOf(PolicyGroup("a", "select", listOf("b")), PolicyGroup("b", "select", listOf("a"))))
        assertFalse(ProfileCompiler().compile(cycle).canActivate)
    }

    @Test fun fallbackIsSelectorWithExplicitRuntimeContract() {
        val p = profile().copy(groups = listOf(PolicyGroup("failover", "fallback", listOf(ss.name, "DIRECT"))))
        val compiled = ProfileCompiler().compile(p)
        val group = json(compiled).getAsJsonArray("outbounds").map { it.asJsonObject }.first { it["tag"].asString == "failover" }
        assertEquals("selector", group["type"].asString)
        assertEquals(ss.name, group["default"].asString)
        assertTrue(compiled.diagnostics.any { it.code == "FALLBACK_CONTROLLER_REQUIRED" })
    }

    @Test fun fallbackUsesPriorityNotLatencyAndKeepsFirstOnFailure() {
        val group = PolicyGroup("f", "fallback", listOf("first", "second", "third"))
        assertEquals("first", GroupProbeController.choose(group, mapOf("first" to 300L, "second" to 10L)))
        assertEquals("second", GroupProbeController.choose(group, mapOf("first" to null, "second" to 10L)))
        assertEquals("first", GroupProbeController.choose(group, emptyMap()))
        assertEquals("second", GroupProbeController.choose(group.copy(options = mapOf("timeout" to "0.2")), mapOf("first" to 300L, "second" to 10L)))
    }

    @Test fun urlTestHonorsToleranceAndZero() {
        val group = PolicyGroup("auto", "url-test", listOf("a", "b"))
        assertEquals("a", GroupProbeController.choose(group, mapOf("a" to 150L, "b" to 70L), "a"))
        assertEquals("b", GroupProbeController.choose(group.copy(options = mapOf("tolerance" to "0")), mapOf("a" to 150L, "b" to 70L), "a"))
    }

    @Test fun unmappedMacRuleCannotBecomeCatchAll() {
        val result = ProfileCompiler().compile(profile(Rule(Condition("PROCESS-NAME", "/Applications/Test.app/Test"), "REJECT")))
        val rules = routeRules(json(result))
        assertEquals(2, rules.size)
        assertEquals("DIRECT", rules.last()["outbound"].asString)
        assertTrue(result.diagnostics.any { it.code == "INACTIVE_PLATFORM_RULE" })
    }

    @Test fun geoipUsesPackagedRuleSetsAndNeverDeprecatedGeoipField() {
        val p = profile(Rule(Condition("GEOIP", "CN"), "DIRECT"))
        val root = json(ProfileCompiler().compile(p))
        assertEquals(setOf("geoip/geoip-cn.srs"), ProfileCompiler.requiredGeoIpFiles(p))
        assertEquals("geoip/geoip-cn.srs", root.getAsJsonObject("route").getAsJsonArray("rule_set")[0].asJsonObject["path"].asString)
        assertFalse(routeRules(root).any { it.has("geoip") })
    }

    @Test fun dnsFakeipIsLimitedToTunAndHostsStayForRealResolution() {
        val p = profile().copy(general = mapOf("dns-server" to "223.5.5.5"), hosts = listOf(HostMapping("internal.example", listOf("10.0.0.1")), HostMapping("*.corp.example", listOf("server:192.168.1.1"))))
        val root = json(ProfileCompiler().compile(p))
        val dns = root.getAsJsonObject("dns")
        val dnsRules = dns.getAsJsonArray("rules")
        assertTrue(dnsRules[0].asJsonObject.has("inbound"))
        assertEquals(3, dnsRules.size())
        assertTrue(dns.getAsJsonArray("servers").map { it.asJsonObject }.any { it["type"].asString == "hosts" })
    }

    @Test fun malformedIpNeverCausesNetworkResolution() {
        val result = ProfileCompiler().compile(profile(Rule(Condition("IP-CIDR", "attacker.example/8"), "DIRECT")))
        assertFalse(result.canActivate)
        assertTrue(result.diagnostics.any { it.code == "INVALID_CIDR" })
    }

    @Test fun staleSelectionsAndDuplicateAppBindingsBlockActivation() {
        val result = ProfileCompiler().compile(profile(), RuntimeOverrides(apps = listOf(AppOverride("org.example.app", "DIRECT"), AppOverride("org.example.app", "REJECT")), selections = mapOf("gone" to "DIRECT")))
        assertFalse(result.canActivate)
        assertTrue(result.diagnostics.any { it.code == "STALE_SELECTION" })
        assertTrue(result.diagnostics.any { it.code == "DUPLICATE_APP" })
    }
    @Test fun everyConfiguredDnsServerParticipatesInResponseRace() {
        val p = profile().copy(general = mapOf("dns-server" to "223.5.5.5, 8.8.8.8, 2001:4860:4860::8888"))
        val dns = json(ProfileCompiler().compile(p)).getAsJsonObject("dns")
        val rules = dns.getAsJsonArray("rules").map { it.asJsonObject }
        val evaluations = rules.filter { it["action"].asString == "evaluate" }
        assertEquals(3, evaluations.size)
        assertFalse(evaluations[0]["speculative"].asBoolean)
        assertTrue(evaluations[1]["speculative"].asBoolean)
        val responses = rules.filter { it["action"].asString == "respond" }
        assertEquals(evaluations.map { it["tag"].asString }, responses.map { it["match_response"].asString })
        assertTrue(responses.all { it["race"].asBoolean && it["response_rcode"].asString == "NOERROR" })
    }

    @Test fun encryptedDnsBootstrapsFromConfiguredPlainDnsWithoutPlainFailureFallback() {
        val p = profile().copy(general = mapOf("dns-server" to "9.9.9.9", "encrypted-dns-server" to "https://dns.example/dns-query"))
        val result = ProfileCompiler().compile(p)
        val dns = json(result).getAsJsonObject("dns")
        val servers = dns.getAsJsonArray("servers").map { it.asJsonObject }
        val encrypted = servers.first { it["type"].asString == "https" }
        val bootstrap = servers.first { it["type"].asString == "udp" }
        assertEquals(bootstrap["tag"].asString, encrypted["domain_resolver"].asString)
        assertEquals(encrypted["tag"].asString, dns["final"].asString)
        assertTrue(result.diagnostics.any { it.code == "ENCRYPTED_DNS_ADAPTED" })
    }

    @Test fun noResolveDoesNotSuppressResolutionNeededByLaterSibling() {
        val expression = Condition("OR", children = listOf(
            Condition("IP-CIDR", "10.0.0.0/8", noResolve = true),
            Condition("IP-CIDR", "192.168.0.0/16")))
        val rules = routeRules(json(ProfileCompiler().compile(profile(Rule(expression, "DIRECT")))))
        val resolve = rules.first { it["action"].asString == "resolve" }
        assertTrue(resolve["invert"].asBoolean)
        assertEquals("10.0.0.0/8", resolve.getAsJsonArray("rules")[0].asJsonObject.getAsJsonArray("ip_cidr")[0].asString)
    }

    @Test fun explicitNoResolveOnWholeRulePreventsAllLogicalResolution() {
        val expression = Condition("AND", children = listOf(Condition("DOMAIN-SUFFIX", "example.org"), Condition("IP-CIDR", "10.0.0.0/8")))
        val rules = routeRules(json(ProfileCompiler().compile(profile(Rule(expression, "DIRECT", listOf("no-resolve"))))))
        assertFalse(rules.any { it["action"].asString == "resolve" })
    }

    @Test fun automaticGroupsUseDistinctControllerPoliciesWithRealMemberSettings() {
        val p = profile().copy(proxies = listOf(ss.copy(options = ss.options + mapOf("test-url" to "https://health.example/", "test-timeout" to "0.5"))),
            groups = listOf(PolicyGroup("automatic", "url-test", listOf(ss.name, "DIRECT"), mapOf("timeout" to "0.9", "tolerance" to "10"))))
        val result = ProfileCompiler().compile(p)
        val groups = json(result).getAsJsonArray("outbounds").map { it.asJsonObject }
        assertEquals("selector", groups.first { it["tag"].asString == "automatic" }["type"].asString)
        assertTrue(result.diagnostics.any { it.code == "URLTEST_CONTROLLER_REQUIRED" })
    }

    @Test fun testBeforeUseAndExcessiveProbeTimeoutAreExplicitErrors() {
        val p = profile().copy(general = mapOf("test-timeout" to "61"), groups = listOf(PolicyGroup("f", "fallback", listOf(ss.name), mapOf("evaluate-before-use" to "true"))))
        val result = ProfileCompiler().compile(p)
        assertFalse(result.canActivate)
        assertTrue(result.diagnostics.any { it.code == "TEST_TIMEOUT_LIMIT" })
        assertTrue(result.diagnostics.any { it.code == "EVALUATE_BEFORE_USE_UNSUPPORTED" })
    }

    @Test fun invalidDnsInputReturnsDiagnosticsNotExceptionsOrConfig() {
        for (address in listOf("", "http://plaintext.example/dns-query", "https://user:password@example.org/dns", "https://", "8.8.8.999", "bad server", "https://[bad]/", "https://example.org:65536/dns-query")) {
            val result = ProfileCompiler().compile(profile().copy(general = mapOf("dns-server" to address)))
            assertFalse("Expected validation failure for DNS input", result.canActivate)
            assertNull(result.json)
        }
    }

    @Test fun automaticSelectionDoesNotThrowWhenAllMembersFail() {
        assertEquals("a", GroupProbeController.choose(PolicyGroup("auto", "url-test", listOf("a", "b")), mapOf("a" to null, "b" to -1L), "b"))
    }

}
