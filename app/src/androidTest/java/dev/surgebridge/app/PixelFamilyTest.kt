package dev.surgebridge.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.UiDevice
import dev.surgebridge.app.data.ProfileStore
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.Ipv6Mode
import dev.surgebridge.core.RoutingMode
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in acceptance on the IPv4-only Wi-Fi, using the installed profile and a separate probe UID. */
@RunWith(AndroidJUnit4::class)
class PixelFamilyTest {
    @Test fun autoOnIpv4Wifi() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pixelFamily") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val cm = inst.targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun report(line: String) = inst.sendStatus(0, Bundle().apply { putString("verification", line) })
        fun await(label: String, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 30_000
            while (!condition()) {
                check(SystemClock.elapsedRealtime() < end) { label }
                SystemClock.sleep(150)
            }
        }
        val pkg = "com.ss.android.ugc.aweme"
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var vm: BridgeViewModel
            activity.onActivity { vm = ViewModelProvider(it)[BridgeViewModel::class.java] }
            await("profile") { !vm.screen.value.busy && vm.screen.value.selected != null }
            val saved = requireNotNull(vm.screen.value.selected)
            check(saved.overrides.mode == RoutingMode.RULE_BASED)
            runBlocking { vm.connect().join() }
            await("auto chose IPv4") {
                val family = CoreController.familyStatus.value
                CoreController.state.value.status == CoreController.Status.RUNNING &&
                    family.mode == Ipv6Mode.AUTO && family.dualStack == false && "底层网络" in family.reason && "没有" in family.reason
            }
            val vpn = cm.allNetworks.single { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
            val lp = requireNotNull(cm.getLinkProperties(vpn))
            check(lp.linkAddresses.none { it.address is Inet6Address })
            check(lp.routes.none { it.isDefaultRoute && it.destination.address is Inet6Address && (android.os.Build.VERSION.SDK_INT < 33 || it.type == android.net.RouteInfo.RTN_UNICAST) })
            val server = lp.dnsServers.first { it is Inet4Address }
            check(dnsAnswerCount(server, 28) == 0)
            check(dnsAnswerCount(server, 1) > 0)
            report("Auto IPv4, Android VPN and TUN DNS A/AAAA verified. " + CoreController.familyStatus.value.reason)

            val probe = "dev.surgebridge.probe.alpha"
            val token = "family-" + SystemClock.elapsedRealtime()
            device.executeShellCommand("am start -W -n $probe/dev.surgebridge.probe.ProbeActivity --es requestId $token --es url https://www.gstatic.com/generate_204")
            var result: JSONObject? = null
            await("independent HTTPS probe") {
                val reply = device.executeShellCommand("run-as $probe cat files/$token.json").trim()
                if (reply.startsWith("{")) result = JSONObject(reply)
                result != null
            }
            check(result!!.optInt("status") == 204) { "HTTPS check: " + result!!.optString("error") }
            await("independent app route") {
                CoreController.connections.value.any { probe in it.packages && it.host == "www.gstatic.com" && it.download > 0 }
            }
            report("Independent app HTTP 204 via " + CoreController.connections.value.last {
                probe in it.packages && it.host == "www.gstatic.com" && it.download > 0
            }.outbound)
            val started = System.currentTimeMillis()
            val seen = mutableMapOf<String, CoreController.ConnectionRecord>()
            device.executeShellCommand("am force-stop $pkg")
            device.executeShellCommand("am start -W -n $pkg/.splash.SplashActivity")
            repeat(42) { index ->
                SystemClock.sleep(850)
                if (index in listOf(9, 19, 29)) {
                    check(device.currentPackageName == pkg) { "Douyin is not foreground" }
                    device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                        device.displayWidth / 2, device.displayHeight / 3, 16)
                }
                CoreController.connections.value.filter { pkg in it.packages && it.createdAt >= started }
                    .forEach { seen[it.id] = it }
            }
            val v6 = seen.values.count { ':' in it.host }
            val bytes = seen.values.sumOf { it.download }
            report("Douyin: " + seen.size + " connections, IPv6 literals=" + v6 + ", received=" + bytes +
                ", exits=" + seen.values.groupingBy { it.outbound }.eachCount())
            check(v6 == 0 && bytes > 1_000_000) { "Expected media traffic on the IPv4 tunnel" }
            val store = ProfileStore(inst.targetContext)
            check(store.read(saved.id).overrides == saved.overrides)
            val original = if (saved.overrides.ipv6Mode == null) "跟随配置 · 自动" else "自动"
            device.executeShellCommand("am start -W --activity-reorder-to-front -a dev.surgebridge.app.SHOW_HOME -n dev.surgebridge.app/.MainActivity")
            fun tap(text: String) = requireNotNull(device.wait(Until.findObject(By.text(text)), 8000)) { "Missing $text" }.click()
            tap(saved.name)
            try {
                tap(original)
                tap("强制双栈")
                await("saved forced dual stack") {
                    store.read(saved.id).overrides.ipv6Mode == Ipv6Mode.DUAL_STACK && CoreController.familyStatus.value.dualStack == true
                }
                tap("强制双栈")
                tap(original)
                await("restored saved settings") {
                    store.read(saved.id).overrides == saved.overrides && CoreController.familyStatus.value.dualStack == false
                }
                report("Profile UI: force dual-stack, restore automatic, all routing overrides retained")
            } finally {
                if (store.read(saved.id).overrides.ipv6Mode != saved.overrides.ipv6Mode)
                    runBlocking { vm.setIpv6Mode(saved.id, saved.overrides.ipv6Mode).join() }
                check(store.read(saved.id).overrides == saved.overrides)
            }
        }
    }

    /** Query the VPN DNS directly so Android's local cache cannot satisfy the check. */
    private fun dnsAnswerCount(server: InetAddress, type: Int): Int {
        val q = byteArrayOf(0x54, 0x42, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            7, 101, 120, 97, 109, 112, 108, 101, 3, 111, 114, 103, 0, 0, type.toByte(), 0, 1)
        return DatagramSocket().use { socket ->
            socket.soTimeout = 5000
            socket.connect(server, 53)
            socket.send(DatagramPacket(q, q.size))
            val answer = DatagramPacket(ByteArray(2048), 2048)
            socket.receive(answer)
            val b = answer.data
            check(answer.length >= 12 && b[0] == q[0] && b[1] == q[1] && b[2].toInt() and 128 != 0 &&
                b[3].toInt() and 15 == 0) { "Expected successful DNS response for type $type" }
            ((b[6].toInt() and 255) shl 8) or (b[7].toInt() and 255)
        }
    }
}
