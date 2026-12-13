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
                appendLine("[General]\nproxy-test-url = http://127.0.0.1:1/")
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
            val ready = SystemClock.elapsedRealtime()
            runBlocking { vm.connect().join() }
            await { CoreController.state.value.status == CoreController.Status.RUNNING }
            report("start ${ready - start} ${SystemClock.elapsedRealtime() - ready}")
            try {
                val connectivity = app.getSystemService(ConnectivityManager::class.java)
                val running = SystemClock.elapsedRealtime()
                fun vpnReady(): Boolean {
                    val network = connectivity.activeNetwork ?: return false
                    if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return false
                    val link = connectivity.getLinkProperties(network) ?: return false
                    return link.dnsServers.isNotEmpty() && link.routes.any { it.isDefaultRoute }
                }
                if (args.getString("waitForNetwork") == "yes") await { vpnReady() }
                report("network ${SystemClock.elapsedRealtime() - running} ${if (vpnReady()) 1 else 0}")
                for (route in listOf("direct", "proxy")) {
                    val host = "$route.bridge.test"
                    val firstOnly = args.getString("firstOnly") == "yes"
                    repeat(if (firstOnly) 1 else 6) { index ->
                        val before = System.nanoTime()
                        val ip = InetAddress.getByName(host)
                        val dns = System.nanoTime()
                        Socket().use { socket ->
                            socket.soTimeout = 5000
                            socket.connect(InetSocketAddress(ip, port), 5000)
                            val connected = System.nanoTime()
                            (factory.createSocket(socket, host, port, true) as SSLSocket).use { tls ->
                                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                                tls.startHandshake()
                                val secure = System.nanoTime()
                                tls.outputStream.write("GET / HTTP/1.0\r\nHost: $host\r\n\r\n".toByteArray())
                                check(tls.inputStream.read() == 72)
                                val first = System.nanoTime()
                                val bytes = tls.inputStream.readBytes().size
                                val finished = System.nanoTime()
                                check(bytes >= 1024 * 1024)
                                val times = listOf(dns-before, connected-dns, secure-connected, first-before, finished-first)
                                report("$route $index " + times.joinToString(" ") { (it / 1000).toString() })
                            }
                        }
                    }
                    await { CoreController.connections.value.any { it.host == host && it.download > 0 &&
                        it.outbound == (if (route == "direct") "DIRECT" else "relay") && it.rule == "DOMAIN,$host" } }
                    if (firstOnly) break
                }
                val runtime = Runtime.getRuntime()
                report("memory ${android.os.Debug.getPss()} ${runtime.totalMemory()-runtime.freeMemory()} cpu ${android.os.Process.getElapsedCpuTime()}")
            } catch (failure: Exception) {
                report("VPN " + CoreController.familyStatus.value.reason)
                CoreController.logs.value.takeLast(8).forEach { report(it.message.take(250)) }
                throw failure
            } finally {
                vm.disconnect()
                await { CoreController.state.value.status == CoreController.Status.STOPPED }
            }
        }
    }
}
