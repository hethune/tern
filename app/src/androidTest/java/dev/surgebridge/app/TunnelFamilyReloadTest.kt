package dev.surgebridge.app

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.Ipv6Mode
import dev.surgebridge.core.ProfileCompiler
import dev.surgebridge.core.ProfileParser
import dev.surgebridge.core.RoutingMode
import dev.surgebridge.core.RuntimeOverrides
import java.net.Inet6Address
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TunnelFamilyReloadTest {
    @Test fun unusableLocalDnsCannotPublishRunningOrCommitAndStopCancelsReadiness() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(UiDevice.getInstance(inst).executeShellCommand("getprop ro.kernel.qemu").trim() == "1")
        val app = inst.targetContext
        check(VpnService.prepare(app) == null)
        val profile = ProfileParser().parse("[Rule]\nFINAL,DIRECT", "readiness-test").profile
        val good = requireNotNull(ProfileCompiler().compile(profile).json)
        val invalid = JSONObject(good).apply {
            val dns = getJSONObject("dns")
            val rules = dns.getJSONArray("rules")
            rules.put(0, JSONObject().put("query_type", "A").put("action", "predefined").put("rcode", "NOERROR"))
        }.toString()
        fun start(json: String) = CoreController.start(app, json, "readiness", profile,
            profileId = "readiness", ipv6Mode = Ipv6Mode.IPV4_ONLY)
        fun stop() {
            CoreController.stop(app)
            awaitUsage("stop during startup") { CoreController.state.value.status == CoreController.Status.STOPPED }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                start(invalid)
                awaitUsage("TUN before DNS readiness") { CoreController.activeService?.tunDescriptor != null }
                check(CoreController.state.value.status == CoreController.Status.STARTING)
                stop()
                start(invalid)
                awaitUsage("DNS readiness timeout") {
                    val state = CoreController.state.value
                    check(state.status != CoreController.Status.RUNNING)
                    state.status == CoreController.Status.ERROR && CoreController.activeService == null
                }
                check("DNS" in CoreController.state.value.message) { CoreController.state.value.message }
                start(good)
                awaitUsage("reconnect") { CoreController.state.value.status == CoreController.Status.RUNNING }
                val service = requireNotNull(CoreController.activeService)
                var committed = false
                val candidate = CoreController.StartRequest(invalid, "readiness", profile,
                    profileId = "readiness", ipv6Mode = Ipv6Mode.IPV4_ONLY)
                runBlocking { check(!service.applyRules(candidate) { committed = true }) }
                check(!committed && CoreController.state.value.status == CoreController.Status.RUNNING)
                check("DNS" in CoreController.state.value.message)
            } finally { stop() }
        }
    }

    @Test fun reloadsKeepRoutingAndRollbackRestoresTheActualTunnel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        assumeTrue(UiDevice.getInstance(instrumentation).executeShellCommand("getprop ro.kernel.qemu").trim() == "1")
        check(VpnService.prepare(app) == null)
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        fun verify(mode: Ipv6Mode, dual: Boolean) = awaitUsage("Android VPN interface and applied family") {
            val status = CoreController.familyStatus.value
            val runtime = CoreController.state.value
            check(runtime.status != CoreController.Status.ERROR) { runtime.message }
            val link = connectivity.allNetworks.asSequence()
                .filter { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
                .mapNotNull(connectivity::getLinkProperties)
                .firstOrNull { properties -> properties.linkAddresses.any { it.address.hostAddress == "172.19.0.1" } }
            runtime.status == CoreController.Status.RUNNING && status.mode == mode &&
                status.dualStack == dual && link != null && link.linkAddresses.any {
                    it.address is Inet6Address && !it.address.isLinkLocalAddress
                } == dual
        }

        val profile = ProfileParser().parse("[Rule]\nFINAL,DIRECT", "tunnel-family-test").profile
        fun prepared(mode: RoutingMode): String {
            val root = JSONObject(requireNotNull(ProfileCompiler().compile(profile, RuntimeOverrides(mode = mode)).json))
            // Use the same app-owned routing namespace that BridgeViewModel adds before native startup.
            root.getJSONObject("experimental").getJSONObject("cache_file").put("cache_id", "surgebridge-profile/family-test")
            return root.toString()
        }
        val base = prepared(RoutingMode.RULE_BASED)
        var request = CoreController.StartRequest(base, "family test", profile, profileId = "family test",
            ipv6Mode = Ipv6Mode.IPV4_ONLY)
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                CoreController.start(app, base, request.name, profile, profileId = request.profileId, ipv6Mode = request.ipv6Mode)
                verify(Ipv6Mode.IPV4_ONLY, false)
                val service = requireNotNull(CoreController.activeService)
                // Change routing after compilation, exactly as the live global switch does.
                runBlocking { CoreController.changeMode(RoutingMode.DIRECT, null) }
                request = request.copy(mode = RoutingMode.DIRECT, ipv6Mode = Ipv6Mode.DUAL_STACK)
                runBlocking { check(service.applyRules(request) {}) }
                verify(Ipv6Mode.DUAL_STACK, true)
                check(CoreController.state.value.mode == RoutingMode.DIRECT)

                // A persistence failure happens after the candidate engine has already been started.
                runBlocking { check(!service.applyRules(request.copy(ipv6Mode = Ipv6Mode.IPV4_ONLY)) { error("test rollback") }) }
                verify(Ipv6Mode.DUAL_STACK, true)
                check(CoreController.state.value.mode == RoutingMode.DIRECT)

                request = request.copy(ipv6Mode = Ipv6Mode.AUTO)
                runBlocking { check(service.applyRules(request) {}) }
                val dual = requireNotNull(CoreController.familyStatus.value.dualStack)
                verify(Ipv6Mode.AUTO, dual)
                val descriptor = requireNotNull(service.tunDescriptor)
                val pin = if (dual) Ipv6Mode.DUAL_STACK else Ipv6Mode.IPV4_ONLY
                val recompiled = prepared(RoutingMode.DIRECT)
                runBlocking { check(service.applyRules(request.copy(config = recompiled, ipv6Mode = pin), familyOnly = true) {}) }
                verify(pin, dual)
                check(service.tunDescriptor === descriptor) { "Pinning the active family restarted the VPN" }
            } finally {
                CoreController.stop(app)
                awaitUsage("tunnel closed") {
                    CoreController.state.value.status == CoreController.Status.STOPPED && CoreController.familyStatus.value.dualStack == null
                }
            }
        }
    }
}
