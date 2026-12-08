package dev.surgebridge.core

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class Ipv6ModeTest {
    private fun profile(general: String = "") = ProfileParser().parse("""
        [General]
        $general
        [Proxy]
        surgebridge-tun = socks5, proxy.example, 1080
        [Host]
        ipv6.example = 2001:db8::1
        [Rule]
        IP-CIDR6,2001:db8::/32,DIRECT
        FINAL,DIRECT
    """.trimIndent()).profile

    @Test fun followsProfileUnlessOverridden() {
        val legacy = Gson().fromJson("{}", RuntimeOverrides::class.java)
        assertNull(legacy.ipv6Mode)
        assertEquals(Ipv6Mode.AUTO, profile().effectiveIpv6Mode(legacy))
        assertEquals(Ipv6Mode.AUTO, profile("ipv6 = false").effectiveIpv6Mode(legacy))
        val cases = mapOf("auto" to Ipv6Mode.AUTO, "off" to Ipv6Mode.IPV4_ONLY,
            "DISABLED" to Ipv6Mode.IPV4_ONLY, "always" to Ipv6Mode.DUAL_STACK)
        for ((value, mode) in cases) {
            val profile = profile("ipv6 = false\nipv6-vif = $value")
            assertTrue(ProfileCompiler().compile(profile).canActivate)
            assertEquals(mode, profile.effectiveIpv6Mode(legacy))
            for (manual in Ipv6Mode.entries) {
                assertEquals(manual, profile.effectiveIpv6Mode(legacy.copy(ipv6Mode = manual)))
            }
        }
    }

    @Test fun validatesTunnelAndDnsPreferencesSeparately() {
        for (invalid in listOf("ipv6-vif = true", "ipv6-vif =", "ipv6 = always")) {
            val result = ProfileCompiler().compile(profile(invalid))
            assertFalse(result.canActivate)
            assertTrue(result.diagnostics.any { it.code == "INVALID_GENERAL" })
        }
        assertTrue(ProfileCompiler().compile(profile("ipv6 = true")).diagnostics.any { it.code == "PLATFORM_GENERAL" })
        assertFalse(ProfileCompiler().compile(profile("ipv6-vif = auto")).diagnostics.any { it.code == "PLATFORM_GENERAL" })
    }

    @Test fun specializesOnlyTunAddressesAndItsClientDns() {
        val config = ProfileCompiler().compile(profile()).json!!
        val v4 = applyTunnelFamily(config, dualStack = false)
        assertEquals(config, applyTunnelFamily(config, dualStack = true))
        assertEquals(v4, applyTunnelFamily(v4, dualStack = false))
        val base = JsonParser.parseString(config).asJsonObject
        val output = JsonParser.parseString(v4).asJsonObject
        assertEquals(base["outbounds"], output["outbounds"])
        assertEquals(base["route"], output["route"])
        assertEquals(base["experimental"], output["experimental"])
        val tun = output.getAsJsonArray("inbounds").single().asJsonObject
        assertEquals("surgebridge-tun-1", tun["tag"].asString)
        assertEquals(listOf("172.19.0.1/30"), tun.getAsJsonArray("address").map { it.asString })
        val dns = output.getAsJsonObject("dns")
        val baseDns = base.getAsJsonObject("dns")
        assertEquals(baseDns["servers"], dns["servers"])
        assertEquals(baseDns["final"], dns["final"])
        val rules = dns.getAsJsonArray("rules")
        val empty = rules.first().asJsonObject
        assertEquals(tun["tag"], empty.getAsJsonArray("inbound").single())
        assertEquals("AAAA", empty["query_type"].asString)
        assertEquals("predefined", empty["action"].asString)
        assertEquals("NOERROR", empty["rcode"].asString)
        assertFalse(empty.has("answer"))
        assertEquals(baseDns.getAsJsonArray("rules").toList(), rules.drop(1))
    }
}
