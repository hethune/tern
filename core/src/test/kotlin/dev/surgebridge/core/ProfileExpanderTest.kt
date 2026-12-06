package dev.surgebridge.core

import org.junit.Assert.*
import org.junit.Test

class ProfileExpanderTest {
    private fun expand(text: String, resources: Map<String, String>): ParseResult = ProfileExpander().expand(ProfileParser().parse(text), ResourceResolver { resources[it] })

    @Test fun nestedResourcesAndDomainSetsExpandInPlace() {
        val result = expand("""
            [Rule]
            DOMAIN,first.test,REJECT
            RULE-SET,https://rules.test/root.list,DIRECT,no-resolve
            FINAL,REJECT
        """.trimIndent(), mapOf(
            "https://rules.test/root.list" to "DOMAIN,single.test\nDOMAIN-SET,domains.list",
            "https://rules.test/domains.list" to ".suffix.test\nexact.test"
        ))
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        val rule = result.profile.rules[1]
        assertEquals(listOf("no-resolve"), rule.options)
        assertEquals("OR", rule.condition.type)
        assertEquals("suffix.test", rule.condition.children[1].children[0].value)
        assertEquals("DOMAIN-SUFFIX", rule.condition.children[1].children[0].type)
        assertEquals("DOMAIN", result.profile.rules.first().condition.type)
    }

    @Test fun resourcesWithMissingOrCircularReferencesCannotActivate() {
        val result = expand("[Rule]\nRULE-SET,a,DIRECT\nRULE-SET,missing,REJECT\nFINAL,DIRECT", mapOf("a" to "RULE-SET,b", "b" to "RULE-SET,a"))
        assertTrue(result.hasErrors)
        assertTrue(result.diagnostics.any { it.code == "RESOURCE_CYCLE" })
        assertTrue(result.diagnostics.any { it.code == "RESOURCE_UNAVAILABLE" })
    }

    @Test fun policySourcesAndIncludesAreGeneric() {
        val result = expand("""
            [Proxy]
            Original = http, original.test, 80
            [Proxy Group]
            Remote = select, policy-path=nodes, policy-regex-filter=^Edge
            All = select, DIRECT, include-all-proxies=true
            Copy = select, include-other-group=Remote
            [Rule]
            FINAL,Copy
        """.trimIndent(), mapOf("nodes" to "Edge North = socks5, north.test, 1080\nAnother = https, another.test, 443"))
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        assertEquals(listOf("Edge North"), result.profile.groups[0].members)
        assertEquals(listOf("DIRECT", "Original", "Edge North", "Another"), result.profile.groups[1].members)
        assertEquals(listOf("Edge North"), result.profile.groups[2].members)
        assertFalse(result.profile.groups[0].options.containsKey("policy-path"))
    }

    @Test fun includeCyclesAndInvalidFilterDiagnoseWithoutCrash() {
        val result = expand("[Proxy Group]\na=select,include-other-group=b,policy-regex-filter=[\nb=select,include-other-group=a\n[Rule]\nFINAL,a", emptyMap())
        assertTrue(result.hasErrors)
        assertTrue(result.diagnostics.any { it.code == "GROUP_INCLUDE_CYCLE" })
        assertTrue(result.diagnostics.any { it.code == "INVALID_POLICY_FILTER" })
    }

    @Test fun inlineRulesetsCanReferenceEachOther() {
        val result = expand("[Ruleset Inner]\nDOMAIN,a.test\n[Ruleset Outer]\nRULE-SET,Inner\nDOMAIN,b.test\n[Rule]\nRULE-SET,Outer,REJECT\nFINAL,DIRECT", emptyMap())
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        assertEquals(listOf("a.test", "b.test"), result.profile.rules[0].condition.children.map { it.value })
    }

    @Test fun networkResolverExceptionsBecomeDiagnostics() {
        val parsed = ProfileParser().parse("[Rule]\nRULE-SET,https://rules.test/a,DIRECT\nFINAL,DIRECT")
        val result = ProfileExpander().expand(parsed, ResourceResolver { throw IllegalStateException("secret URL credentials") })
        assertTrue(result.hasErrors)
        assertFalse(result.diagnostics.toString().contains("secret URL credentials"))
    }
    @Test fun noResolveSurvivesSingleEntryAndNestedSets() {
        val result = expand("[Rule]\nRULE-SET,outer,DIRECT\nFINAL,DIRECT", mapOf(
            "outer" to "RULE-SET,inner", "inner" to "IP-CIDR,10.0.0.0/8,no-resolve"
        ))
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        assertTrue(result.profile.rules.first().condition.noResolve)
        assertEquals("IP-CIDR", result.profile.rules.first().condition.type)
    }

    @Test fun sharedPolicySourceCanPopulateMultipleGroups() {
        val result = expand("[Proxy Group]\na=select,policy-path=nodes\nb=select,policy-path=nodes\n[Rule]\nFINAL,a", mapOf("nodes" to "Edge=http,edge.test,80"))
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        assertEquals(1, result.profile.proxies.size)
        assertEquals(listOf("Edge"), result.profile.groups[0].members)
        assertEquals(listOf("Edge"), result.profile.groups[1].members)
    }

    @Test fun lanIsAvailableWithoutNetworkAndSystemIsNotGuessed() {
        val lan = expand("[Rule]\nRULE-SET,LAN,DIRECT,no-resolve\nFINAL,REJECT", emptyMap())
        assertFalse(lan.diagnostics.toString(), lan.hasErrors)
        assertTrue(lan.profile.rules.first().condition.children.any { it.type == "IP-CIDR6" })
        val system = expand("[Rule]\nRULE-SET,SYSTEM,DIRECT\nFINAL,REJECT", emptyMap())
        assertTrue(system.diagnostics.any { it.code == "PLATFORM_RULE_SET" })
    }

    @Test fun nestedLocalReferencesResolveRelativeToTheirResource() {
        val result = expand("[Rule]\nRULE-SET,rules/main.list,DIRECT\nFINAL,REJECT", mapOf(
            "rules/main.list" to "RULE-SET,../shared.list", "shared.list" to "DOMAIN,example.test"
        ))
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        assertEquals("example.test", result.profile.rules.first().condition.value)
    }

    @Test fun processRuleInsideInlineSetIsAnErrorNotSilentOmission() {
        val result = expand("[Ruleset desktop]\nDOMAIN,example.test\nPROCESS-NAME,DesktopApp\n[Rule]\nRULE-SET,desktop,REJECT\nFINAL,DIRECT", emptyMap())
        assertTrue(result.hasErrors)
        assertTrue(result.diagnostics.any { it.code == "RESOURCE_SYNTAX" })
    }

}
