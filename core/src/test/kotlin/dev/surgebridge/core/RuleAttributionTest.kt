package dev.surgebridge.core

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class RuleAttributionTest {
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
