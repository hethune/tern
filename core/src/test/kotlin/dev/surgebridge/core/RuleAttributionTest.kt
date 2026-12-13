package dev.surgebridge.core

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class RuleAttributionTest {
    @Test fun onlyAdjacentDomainsWithIdenticalRoutingSemanticsAreBatched() {
        val profile = ProfileParser().parse("""
            [Rule]
            DOMAIN,x.example,DIRECT
            DOMAIN,Bücher.example,DIRECT
            DOMAIN,x.EXAMPLE,DIRECT
            DOMAIN,y.example,REJECT
            DOMAIN,z.example,REJECT,no-resolve
            DOMAIN-SUFFIX,test,REJECT
            DOMAIN-SUFFIX,example.test,REJECT
            DOMAIN-KEYWORD,something,REJECT
            DOMAIN-SUFFIX,another.test,REJECT
            FINAL,DIRECT
        """.trimIndent()).profile
        val compiled = ProfileCompiler().compile(profile)
        assertTrue(compiled.diagnostics.toString(), compiled.canActivate)
        val native = JsonParser.parseString(compiled.json).asJsonObject["route"].asJsonObject["rules"].asJsonArray
        val grouped = native.withIndex().filter { it.value.asJsonObject.has("domain") }
        assertEquals(listOf(2, 1, 1), grouped.map { it.value.asJsonObject["domain"].asJsonArray.size() })
        val exact = compiled.ruleAttributions.getValue(grouped.first().index)
        assertEquals(2, exact.forHost("X.example.").location?.line)
        assertEquals(3, exact.forHost("xn--bcher-kva.example").location?.line)
        assertEquals(3, exact.forHost("BÜCHER.example").location?.line)
        assertNull(exact.forHost("sub.x.example").location)
        val suffixes = native.withIndex().filter { it.value.asJsonObject.has("domain_suffix") }
        assertEquals(listOf(2, 1), suffixes.map { it.value.asJsonObject["domain_suffix"].asJsonArray.size() })
        val suffix = compiled.ruleAttributions.getValue(suffixes.first().index)
        assertEquals(7, suffix.forHost("sub.example.test").location?.line)
        assertNull(suffix.forHost("nottest").location)
    }

    @Test fun mergedResourceEntriesUseFirstMatchingLineAcrossSourceFiles() {
        val parsed = ProfileParser().parse("[Rule]\nDOMAIN-SUFFIX,deep.example.test,DIRECT\nDOMAIN-SET,inner.list,DIRECT\nFINAL,REJECT")
        val expanded = ProfileExpander().expand(parsed, ResourceResolver { "# list\n.example.test\n.other.test" })
        val result = ProfileCompiler().compile(expanded.profile)
        assertTrue(result.canActivate)
        val batch = result.ruleAttributions.values.single { it.description == "DOMAIN-SUFFIX" }
        assertEquals(2, batch.forHost("a.deep.example.test").location?.line)
        assertEquals("DOMAIN-SUFFIX,deep.example.test", batch.forHost("a.deep.example.test").description)
        assertEquals(SourceLocation("inner.list", 2), batch.forHost("example.test").location)
        assertEquals(SourceLocation("inner.list", 3), batch.forHost("www.other.test").location)
    }

    @Test fun nativeTerminalIndexesIdentifyOriginalAppResourceAndFallback() {
        val parsed = ProfileParser().parse("[Rule]\nRULE-SET,inner.list,REJECT\nFINAL,DIRECT", "first.conf")
        val expanded = ProfileExpander().expand(parsed, ResourceResolver { "# comment\nIP-CIDR,192.0.2.0/24\nDOMAIN-SUFFIX,example.test" })
        val compiled = ProfileCompiler().compile(expanded.profile, RuntimeOverrides(apps = listOf(AppOverride("test.app", "DIRECT"))))
        assertTrue(compiled.diagnostics.toString(), compiled.canActivate)
        val native = JsonParser.parseString(compiled.json).asJsonObject["route"].asJsonObject["rules"].asJsonArray
        for ((index, rule) in native.withIndex()) {
            val obj = rule.asJsonObject
            val entry = compiled.ruleAttributions[index]
            when {
                obj["action"].asString in setOf("resolve", "hijack-dns") -> assertNull(entry)
                obj.has("package_name") -> assertEquals(RuleAttribution("App · test.app", "DIRECT"), entry)
                obj.has("ip_cidr") -> assertEquals(SourceLocation("inner.list", 2), entry?.location)
                obj.has("domain_suffix") -> assertEquals(SourceLocation("inner.list", 3), entry?.location)
                entry?.description == "FINAL" -> assertEquals(SourceLocation("first.conf", 3), entry.location)
            }
        }
        assertEquals(setOf("IP-CIDR,192.0.2.0/24", "DOMAIN-SUFFIX,example.test", "FINAL"),
            compiled.ruleAttributions.values.filter { it.location != null }.map { it.description }.toSet())
    }

    @Test fun sourceLinksHideSignedPathsAndCredentials() {
        val source = SourceLocation("https://user:secret@rules.test/private-key/resource.list?access=token", 12)
        assertEquals(SourceLocation("rules.test/resource.list", 12), source.forDisplay())
    }
}
