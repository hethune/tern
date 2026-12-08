package dev.surgebridge.app.runtime

import dev.surgebridge.core.Ipv6Mode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicInteger

class FamilyPolicyTest {
    private val wifi = FamilyLink(1, "wlan0", setOf("192.0.2.7"), setOf("2001:db8::7"),
        setOf("192.0.2.1"), setOf("fe80::1"), false)
    private val policy = FamilyPolicy()

    @Test fun missingIpv6AddressOrDefaultNeverProbes() {
        for (link in listOf(wifi.copy(ipv6Addresses = emptySet()), wifi.copy(ipv6DefaultRoutes = emptySet()))) {
            policy.configure(Ipv6Mode.AUTO, link)
            assertFalse(policy.decision.dualStack)
            assertFalse(policy.shouldProbe)
            assertNull(policy.probeResult(policy.generation, true))
        }
    }

    @Test fun nativeIpv6OnlyAndNat64NeedNoPublicProbe() {
        for (link in listOf(wifi.copy(ipv4Addresses = emptySet()), wifi.copy(ipv4DefaultRoutes = emptySet()), wifi.copy(nat64 = true))) {
            policy.configure(Ipv6Mode.AUTO, link)
            assertTrue(policy.decision.dualStack)
            assertFalse(policy.shouldProbe)
            assertNull(policy.probeResult(policy.generation, false))
        }
    }

    @Test fun reachabilityRequiresTwoFailedRoundsToDowngradeAndRecovers() {
        policy.configure(Ipv6Mode.AUTO, wifi)
        val token = policy.generation
        assertTrue(policy.shouldProbe)
        assertFalse(policy.decision.dualStack)
        assertEquals(300_000L, policy.probeResult(token, true))
        assertTrue(policy.decision.dualStack)
        assertEquals(30_000L, policy.probeResult(token, false))
        assertTrue(policy.decision.dualStack)
        assertFalse(policy.configure(Ipv6Mode.AUTO, wifi.copy()))
        for (retry in listOf(60_000L, 120_000L, 240_000L, 300_000L, 300_000L)) {
            assertEquals(retry, policy.probeResult(token, false))
            assertFalse(policy.decision.dualStack)
        }
        assertEquals(300_000L, policy.probeResult(token, true))
        assertTrue(policy.decision.dualStack)
        assertEquals(30_000L, policy.probeResult(token, false))
        assertTrue(policy.decision.dualStack)
    }

    @Test fun lateProbeCannotSwitchNewNetworkAndTemporaryOfflineKeepsEstablishedFamily() {
        policy.configure(Ipv6Mode.AUTO, wifi)
        val old = policy.generation
        policy.probeResult(old, true)
        policy.configure(Ipv6Mode.AUTO, null)
        assertTrue(policy.decision.dualStack)
        assertFalse(policy.shouldProbe)
        policy.configure(Ipv6Mode.AUTO, wifi.copy(networkId = 2))
        assertFalse(policy.decision.dualStack)
        assertNull(policy.probeResult(old, true))
        assertFalse(policy.decision.dualStack)
        val beforeNewRoute = policy.generation
        policy.configure(Ipv6Mode.AUTO, wifi.copy(networkId = 2, ipv6DefaultRoutes = setOf("fe80::8")))
        assertNull(policy.probeResult(beforeNewRoute, true))
    }

    @Test fun manualOverrideCancelsAnInflightProbeEvenOnIpv6OnlyNetworks() {
        policy.configure(Ipv6Mode.AUTO, wifi)
        val previous = policy.generation
        policy.configure(Ipv6Mode.IPV4_ONLY, wifi.copy(nat64 = true))
        assertNull(policy.probeResult(previous, true))
        assertFalse(policy.decision.dualStack)
        assertFalse(policy.shouldProbe)
        policy.configure(Ipv6Mode.DUAL_STACK, wifi.copy(ipv6Addresses = emptySet()))
        assertTrue(policy.decision.dualStack)
        assertFalse(policy.shouldProbe)
    }

    @Test fun probesUseTwoIndependentIpv6LiteralsConcurrentlyAndEitherSuccessCounts() = runBlocking {
        for (winner in listOf(0x26, 0x20, -1)) {
            val started = AtomicInteger()
            val both = CompletableDeferred<Unit>()
            val reachable = withTimeout(3_000) {
                probeIpv6Paths { address ->
                    assertTrue(address is Inet6Address)
                    if (started.incrementAndGet() == 2) both.complete(Unit)
                    both.await()
                    address.address.first().toInt() == winner
                }
            }
            assertEquals(2, started.get())
            assertEquals(winner != -1, reachable)
        }
    }
}
