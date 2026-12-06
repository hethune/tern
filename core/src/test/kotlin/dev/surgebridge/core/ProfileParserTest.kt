package dev.surgebridge.core

import org.junit.Assert.*
import org.junit.Test

class ProfileParserTest {
    private val parser = ProfileParser()

    @Test fun quotedPasswordsCommentsAndNames() {
        val result = parser.parse("""
            [General]
            proxy-test-url = https://example.test/path?q=a#part // comment
            [Proxy]
            "Tokyo, Edge" = ss, example.test, 443, encrypt-method=aes-128-gcm, password="abc, # ; // = xyz"
            [Proxy Group]
            "My group" = select, "Tokyo, Edge", DIRECT
            [Rule]
            DOMAIN-SUFFIX,example.test,My group // a comment
            FINAL,DIRECT
        """.trimIndent())
        assertFalse(result.hasErrors)
        assertEquals("abc, # ; // = xyz", result.profile.proxies.single().options["password"])
        assertEquals("https://example.test/path?q=a#part", result.profile.general["proxy-test-url"])
        assertEquals(listOf("Tokyo, Edge", "DIRECT"), result.profile.groups.single().members)
    }

    @Test fun nestedLogicalRulesKeepOrder() {
        val result = parser.parse("""
            [Rule]
            AND,((DOMAIN-SUFFIX,example.test),(NOT,((PROTOCOL,UDP)))),DIRECT
            DOMAIN-SUFFIX,example.test,REJECT
            DOMAIN-SUFFIX,example.test,DIRECT
            FINAL,DIRECT
        """.trimIndent())
        assertFalse(result.diagnostics.toString(), result.hasErrors)
        val rule = result.profile.rules.first()
        assertEquals("AND", rule.condition.type)
        assertEquals("NOT", rule.condition.children[1].type)
        assertEquals("UDP", rule.condition.children[1].children.single().value)
        assertEquals(listOf("DIRECT", "REJECT", "DIRECT", "DIRECT"), result.profile.rules.map { it.policy })
    }

    @Test fun malformedInputHasSourceAndDoesNotLeakSecret() {
        val result = parser.parse("[Proxy]\nsecret = ss, host, invalid, password=TOP_SECRET\n[Rule]\nFINAL,DIRECT", "test.conf")
        assertTrue(result.hasErrors)
        assertEquals(2, result.diagnostics.first().location.line)
        assertFalse(result.diagnostics.toString().contains("TOP_SECRET"))
    }

    @Test fun ignoredSectionsNeverKeepCertificates() {
        val result = parser.parse("[MITM]\nca-p12 = PRIVATE_CERT\nca-passphrase = PRIVATE_PASSWORD\n[Rule]\nUSER-AGENT,SomeAgent,REJECT\nFINAL,DIRECT")
        assertEquals(3, result.profile.ignored.size)
        assertFalse(result.toString().contains("PRIVATE_CERT"))
        assertFalse(result.toString().contains("PRIVATE_PASSWORD"))
        assertEquals(1, result.profile.rules.size)
    }

    @Test fun missingFinalUnknownGeneralAndCyclesAreErrors() {
        val result = parser.parse("[General]\nmystery-routing = true\n[Proxy Group]\na = select,b\nb = select,a\n[Rule]\nDOMAIN,example.test,a")
        val codes = CapabilityRegistry.validate(result.profile).map { it.code }
        assertTrue("MISSING_FINAL" in codes)
        assertTrue("UNSUPPORTED_GENERAL" in codes)
        assertTrue("GROUP_CYCLE" in codes)
    }

    @Test fun unknownLogicalHttpOperandOmitsWholeRule() {
        val result = parser.parse("[Rule]\nOR,((DOMAIN,example.test),(USER-AGENT,Test)),REJECT\nFINAL,DIRECT")
        assertEquals(1, result.profile.rules.size)
        assertEquals(1, result.profile.ignored.size)
        assertTrue(result.diagnostics.any { it.code == "HTTP_RULE_IGNORED" })
    }

    @Test fun duplicateOptionsAndUnbalancedSyntaxFail() {
        val result = parser.parse("[Proxy]\nx = ss, test, 1, password=a,password=b\n[Rule]\nAND,((DOMAIN,x),(PROTOCOL,TCP),DIRECT\nFINAL,DIRECT")
        assertEquals(2, result.diagnostics.count { it.code == "SYNTAX_ERROR" })
    }

    @Test fun processRuleIsRetainedForBinding() {
        val result = parser.parse("[Rule]\nPROCESS-NAME,/Applications/App Name.app/Contents/App,REJECT\nFINAL,DIRECT")
        assertEquals("PROCESS-NAME", result.profile.rules.first().condition.type)
        assertTrue(result.diagnostics.any { it.code == "PROCESS_BINDING_REQUIRED" })
    }
    @Test fun excessiveExpressionNestingProducesDiagnostic() {
        val deep = "[Rule]\n" + "(".repeat(65) + "DOMAIN,test" + ")".repeat(65) + ",DIRECT\nFINAL,DIRECT"
        val result = parser.parse(deep)
        assertTrue(result.hasErrors)
        assertTrue(result.diagnostics.any { it.message.contains("nesting limit") })
    }

}
