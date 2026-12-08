package dev.surgebridge.core

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class DomainOverrideTest {
    @Test fun extractsHostWithoutKeepingPathCredentialsOrPort() {
        assertEquals("xn--bcher-kva.example", RuleHosts.normalize(" https://user:pass@Bücher.Example.:443/path?key=value#fragment "))
        assertEquals("m.example.org", RuleHosts.normalize("M.example.org:443/path"))
        for (invalid in listOf("", "192.0.2.1", "127.1", "0x7f000001", "https://[2001:db8::1]/", "foo..org", "*.org", "bad name", "http://", "example.org:99999")) {
            assertNull(invalid, RuleHosts.normalize(invalid))
        }
    }

    @Test fun suffixChoicesRespectPrivateWildcardExceptionAndDefaultPslRules() {
        assertEquals(listOf("m.media.example.co.uk", "media.example.co.uk", "example.co.uk"), RuleHosts.scopes("m.media.example.co.uk"))
        assertEquals(emptyList<String>(), RuleHosts.scopes("co.uk"))
        assertEquals(listOf("sub.tenant.github.io", "tenant.github.io"), RuleHosts.scopes("sub.tenant.github.io"))
        assertEquals(listOf("tenant.foo.ck"), RuleHosts.scopes("tenant.foo.ck"))
        assertEquals(listOf("foo.www.ck", "www.ck"), RuleHosts.scopes("foo.www.ck"))
        assertEquals(listOf("one.two.test", "two.test"), RuleHosts.scopes("one.two.test"))
        assertEquals(emptyList<String>(), RuleHosts.scopes("localhost"))
    }

    @Test fun domainEditsReplaceMoveToFrontAndRemoveWithoutChangingOtherRules() {
        val base = RuntimeOverrides().withDomainPolicy("X.example.com", false, "DIRECT")
            .withDomainPolicy("example.com", true, "REJECT")
        val suffix = base.domains.first()
        assertTrue(RuleHosts.matches(suffix, "x.example.com"))
        assertTrue(RuleHosts.matches(suffix, "example.com"))
        assertFalse(RuleHosts.matches(suffix, "notexample.com"))
        assertFalse(RuleHosts.matches(base.domains.last(), "y.x.example.com"))
        val promoted = base.withDomainPolicy("X.EXAMPLE.COM.", false, "REJECT")
        assertEquals(listOf(DomainOverride("x.example.com", false, "REJECT"), suffix), promoted.domains)
        assertEquals(listOf(suffix), promoted.withDomainPolicy("x.example.com", false, null).domains)
    }

    @Test fun compiledMatcherOrderAndAttributionFollowTheSavedRules() {
        val profile = ProfileParser().parse("[Rule]\nDOMAIN,x.example.com,REJECT\nFINAL,DIRECT").profile
        val edits = RuntimeOverrides(apps = listOf(AppOverride("test.app", "DIRECT")))
            .withDomainPolicy("x.example.com", false, "DIRECT").withDomainPolicy("example.com", true, "REJECT")
        val compiled = ProfileCompiler().compile(profile, edits)
        assertTrue(compiled.diagnostics.toString(), compiled.canActivate)
        val entries = compiled.ruleAttributions.toSortedMap().entries.toList()
        assertEquals(listOf("全局直连", "App · test.app", "自定义 · DOMAIN-SUFFIX,example.com",
            "自定义 · DOMAIN,x.example.com", "DOMAIN,x.example.com", "FINAL"), entries.map { it.value.description })
        val rules = JsonParser.parseString(compiled.json).asJsonObject["route"].asJsonObject["rules"].asJsonArray
        assertEquals("example.com", rules[entries[2].key].asJsonObject["domain_suffix"].asJsonArray[0].asString)
        assertEquals("x.example.com", rules[entries[3].key].asJsonObject["domain"].asJsonArray[0].asString)
        for (bad in listOf(DomainOverride("co.uk", true, "DIRECT"), DomainOverride("192.0.2.1", false, "DIRECT"), DomainOverride("x.example.com", false, "missing"))) {
            assertFalse(ProfileCompiler().compile(profile, edits.copy(domains = listOf(bad))).canActivate)
        }
    }

    @Test fun oldAndNewOverridesDeserializeWithStableOrder() {
        val gson = Gson()
        assertEquals(emptyList<DomainOverride>(), gson.fromJson("""{"apps":[],"mode":"DIRECT"}""", RuntimeOverrides::class.java).domains)
        val edits = RuntimeOverrides().withDomainPolicy("x.example.org", false, "DIRECT").withDomainPolicy("example.org", true, "REJECT")
        assertEquals(edits, gson.fromJson(gson.toJson(edits), RuntimeOverrides::class.java))
    }
}
