package dev.surgebridge.core

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class RoutingModeTest {
    private val profile = ProfileParser().parse("""
        [Proxy]
        surgebridge-global = socks5, example.org, 1080
        [Proxy Group]
        First = select, surgebridge-global
        Nested = select, First
        Mixed = select, First, DIRECT
        Unsafe = select, Mixed
        [Rule]
        DOMAIN,blocked.example,REJECT
        FINAL,DIRECT
    """.trimIndent()).profile

    @Test fun selectsOnlyProxyBackedTargetsAndRegistersEveryModeAtStartup() {
        assertEquals(listOf("surgebridge-global", "First", "Nested"), profile.globalProxyTargets())
        val overrides = RuntimeOverrides(apps = listOf(AppOverride("org.test.client", "REJECT")),
            mode = RoutingMode.GLOBAL, globalTarget = "Nested")
        val result = ProfileCompiler().compile(profile, overrides)
        assertTrue(result.diagnostics.toString(), result.canActivate)
        val root = JsonParser.parseString(result.json).asJsonObject
        val rules = root["route"].asJsonObject["rules"].asJsonArray.map { it.asJsonObject }
        assertEquals("hijack-dns", rules[0]["action"].asString)
        assertEquals("Direct", rules[1]["clash_mode"].asString)
        assertEquals("DIRECT", rules[1]["outbound"].asString)
        assertEquals("Global", rules[2]["clash_mode"].asString)
        assertEquals("surgebridge-global-1", rules[2]["outbound"].asString)
        assertTrue(rules[3].has("package_name"))
        assertEquals("Rule", rules.last()["clash_mode"].asString)
        val target = root["outbounds"].asJsonArray.map { it.asJsonObject }.single { it["tag"].asString == profile.globalSelectorTag() }
        assertEquals("Nested", target["default"].asString)
        assertEquals("Global", root["experimental"].asJsonObject["clash_api"].asJsonObject["default_mode"].asString)
    }

    @Test fun restoresRuleModeForMissingTargetsAndMigratesLegacyOverrides() {
        val legacy = Gson().fromJson("""{"apps":[],"selections":{},"credentials":{}}""", RuntimeOverrides::class.java)
        assertEquals(RoutingMode.RULE_BASED, legacy.mode)
        assertNull(legacy.globalTarget)
        val missing = legacy.copy(mode = RoutingMode.GLOBAL, globalTarget = "gone")
        assertFalse(ProfileCompiler().compile(profile, missing).canActivate)
        assertEquals(legacy, missing.withAvailableTargets(profile.globalProxyTargets()))
        val directOnly = Profile(rules = listOf(Rule(Condition("FINAL"), "DIRECT")))
        assertTrue(directOnly.globalProxyTargets().isEmpty())
        assertTrue(ProfileCompiler().compile(directOnly, legacy.copy(mode = RoutingMode.DIRECT)).canActivate)
    }
}
