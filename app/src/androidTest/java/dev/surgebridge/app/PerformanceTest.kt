package dev.surgebridge.app

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.surgebridge.app.data.ProfileStore
import dev.surgebridge.app.data.SavedProfile
import dev.surgebridge.app.runtime.CoreController
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One process-cold iteration. The host runner supplies a disposable, pinned TLS origin. */
@RunWith(AndroidJUnit4::class)
class PerformanceTest {
    @Test fun coldStartAndRequests() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("benchPort"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        check(UiDevice.getInstance(inst).executeShellCommand("getprop ro.kernel.qemu").trim() == "1")
        check(VpnService.prepare(app) == null)
        val port = args.getString("benchPort")!!.toInt()
        val relay = args.getString("relay")!!.toInt()
        val health = args.getString("healthPort")!!.toInt()
        val noVpn = args.getString("noVpn") == "yes"
        val firstOnly = args.getString("firstOnly") == "yes"
        val password = args.getString("password")!!
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(
            Base64.decode(args.getString("certificate"), Base64.DEFAULT).inputStream())
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("bench", cert)
        })
        val factory = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
        fun report(message: String) = inst.sendStatus(0, Bundle().apply { putString("perf", message) })
        fun await(predicate: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 30000
            while (!predicate()) {
                check(SystemClock.elapsedRealtime() < end) { "Timeout: " + CoreController.state.value.status }
                SystemClock.sleep(5)
            }
        }
        val store = ProfileStore(app)
        if (args.getString("seed") == "yes") {
            val source = buildString {
                appendLine("[General]\nproxy-test-url = http://127.0.0.1:$health/")
                appendLine("[Proxy]\nrelay = ss, 10.0.2.2, $relay, encrypt-method=chacha20-ietf-poly1305, password=$password")
                appendLine("[Host]\ndirect.bridge.test = 10.0.2.2\nproxy.bridge.test = 10.0.2.2")
                appendLine("[Rule]")
                repeat(23) { appendLine("IP-CIDR,192.0.2.$it/32,REJECT") }
                repeat(4600) { appendLine("DOMAIN-SUFFIX,h$it.bridge.test," + if (it / 100 % 2 == 0) "DIRECT" else "relay") }
                appendLine("DOMAIN,other.bridge.test,DIRECT\nDOMAIN,direct.bridge.test,DIRECT")
                appendLine("DOMAIN,unused.bridge.test,relay\nDOMAIN,proxy.bridge.test,relay\nFINAL,REJECT")
            }
            store.save(SavedProfile(id = "bench", name = "bench", text = source))
            return
        }
        val start = SystemClock.elapsedRealtime()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var vm: BridgeViewModel
            activity.onActivity { vm = ViewModelProvider(it)[BridgeViewModel::class.java] }
            await { !vm.screen.value.busy && vm.screen.value.selected?.id == "bench" && vm.screen.value.compiled != null }
            val connectivity = app.getSystemService(ConnectivityManager::class.java)
            fun vpnReady(): Boolean {
                val network = connectivity.activeNetwork ?: return false
                if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return false
                val link = connectivity.getLinkProperties(network) ?: return false
                return link.dnsServers.isNotEmpty() && link.routes.any { it.isDefaultRoute }
            }
            val count = args.getString("batchSize")!!.toInt()
            repeat(count) { round ->
                val position = args.getString("offset")!!.toInt() + round
                val proxyFirst = when (args.getString("route")) {
                    "alternate" -> position % 2 != 0
                    "proxy" -> true
                    else -> false
                }
                val routes = when {
                    noVpn -> listOf("control")
                    proxyFirst -> listOf("proxy", "direct")
                    else -> listOf("direct", "proxy")
                }
                val ready = SystemClock.elapsedRealtime()
                val clicked = System.nanoTime()
                var stage = "activation"
                report("attempt $position ${routes.first()}")
                try {
                    if (!noVpn) {
                        runBlocking { vm.connect().join() }
                        await {
                            check(CoreController.state.value.status != CoreController.Status.ERROR) { CoreController.state.value.message }
                            CoreController.state.value.status == CoreController.Status.RUNNING
                        }
                    } else check(!vpnReady())
                    val running = SystemClock.elapsedRealtime()
                    report("start ${if (round == 0) ready - start else -1} ${running - ready}")
                    if (!noVpn && args.getString("waitForNetwork") == "yes") await { vpnReady() }
                    report("network ${SystemClock.elapsedRealtime() - running} ${if (vpnReady()) 1 else 0}")
                    val timing = if (!noVpn) CoreController.logs.value.lastOrNull { it.message.startsWith("VPN 就绪 ·") } else null
                    for (route in routes) {
                        val host = "$route.bridge.test"
                        repeat(if (firstOnly) 1 else 6) { index ->
                            stage = "$route.dns"
                            val before = System.nanoTime()
                            val ip = InetAddress.getByName(if (noVpn) "10.0.2.2" else host)
                            val dns = System.nanoTime()
                            stage = "$route.tcp"
                            Socket().use { socket ->
                                socket.soTimeout = 5000
                                socket.connect(InetSocketAddress(ip, port), 5000)
                                val connected = System.nanoTime()
                                stage = "$route.tls"
                                (factory.createSocket(socket, host, port, true) as SSLSocket).use { tls ->
                                    tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                                    tls.startHandshake()
                                    val secure = System.nanoTime()
                                    stage = "$route.http"
                                    tls.outputStream.write("GET /$position/$index HTTP/1.0\r\nHost: $host\r\n\r\n".toByteArray())
                                    check(tls.inputStream.read() == 72)
                                    val first = System.nanoTime()
                                    val bytes = tls.inputStream.readBytes().size
                                    val finished = System.nanoTime()
                                    check(bytes >= 1024 * 1024)
                                    val times = listOf(dns-before, connected-dns, secure-connected, first-before, finished-first)
                                    report("$route $index " + times.joinToString(" ") { (it / 1000).toString() })
                                    if (!noVpn && route == routes.first() && index == 0) report("click_$route ${(first - clicked) / 1000}")
                                }
                            }
                        }
                        stage = "$route.attribution"
                        if (!noVpn) await { CoreController.connections.value.any { it.host == host && it.download > 0 &&
                            it.outbound == (if (route == "direct") "DIRECT" else "relay") && it.rule == "DOMAIN,$host" } }
                        if (firstOnly) break
                    }
                    if (timing != null) report("readiness " + Regex("[0-9]+").findAll(timing.message).joinToString(" ") { it.value })
                    val runtime = Runtime.getRuntime()
                    report("memory ${android.os.Debug.getPss()} ${runtime.totalMemory()-runtime.freeMemory()} cpu ${android.os.Process.getElapsedCpuTime()}")
                    report("passed $position")
                } catch (failure: Exception) {
                    report("failed $position $stage ${failure.javaClass.simpleName} ${failure.message?.take(150)}")
                    CoreController.logs.value.takeLast(12).forEach { report("trace " + it.message.take(200)) }
                } finally {
                    if (!noVpn && CoreController.state.value.status !in listOf(CoreController.Status.STOPPED, CoreController.Status.ERROR)) {
                        vm.disconnect()
                        await { CoreController.state.value.status == CoreController.Status.STOPPED }
                    }
                    if (!noVpn) await { !vpnReady() }
                }
            }
        }
    }
}
