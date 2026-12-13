package dev.surgebridge.app

import android.net.VpnService
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.surgebridge.app.data.ProfileStore
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.RoutingMode
import dev.surgebridge.app.runtime.ProbeStatus
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException

/** Real VPN/network integration. Run only via scripts/device-smoke.sh on a disposable emulator. */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app get() = instrumentation.targetContext
    private val alpha = "dev.surgebridge.probe.alpha"
    private val beta = "dev.surgebridge.probe.beta"

    @Test fun importedProfileRoutesDomainsShadowsocksAndDistinctAppUids() {
        check(device.executeShellCommand("getprop ro.kernel.qemu").trim() == "1") { "Refusing to run networking smoke test on a physical device" }
        val arguments = InstrumentationRegistry.getArguments()
        val runId = arguments.getString("runId") ?: error("Run through scripts/device-smoke.sh")
        require(runId.matches(Regex("[a-z0-9-]{1,60}")))
        val httpPort = arguments.getString("httpPort")!!.toInt().also { require(it in 1024..65535) }
        val ssPort = arguments.getString("ssPort")!!.toInt().also { require(it in 1024..65535) }
        val ssPassword = arguments.getString("ssPassword")!!.also { require(it.matches(Regex("[A-Za-z0-9_-]{16,100}"))) }
        val allow = "allow-$runId.bridge.test"
        val block = "block-$runId.bridge.test"
        val checks = JSONArray()
        val report = JSONObject().put("runId", runId).put("passed", false).put("checks", checks)
        var importedId: String? = null
        var secondId: String? = null
        val sourceName = "smoke-$runId.conf"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: BridgeViewModel
                scenario.onActivity { model = ViewModelProvider(it)[BridgeViewModel::class.java] }
                waitUntil("home ready before app scan") { !model.screen.value.busy }
                check(model.screen.value.apps.isEmpty())
                scenario.onActivity { model.loadApps() }
                waitUntil("installed probe apps") { !model.screen.value.busy && model.screen.value.apps.any { it.packageName == alpha } && model.screen.value.apps.any { it.packageName == beta } }
                val alphaUid = model.screen.value.apps.first { it.packageName == alpha }.uid
                val betaUid = model.screen.value.apps.first { it.packageName == beta }.uid
                assertNotEquals("Probe applications must have different Linux UIDs", alphaUid, betaUid)
                val importButton = device.wait(Until.findObject(By.text("导入配置")), 10000)
                    ?: error("Normal configuration import button is absent")
                importButton.click()
                var document = device.wait(Until.findObject(By.text(sourceName)), 5000)
                if (document == null) {
                    val roots = device.findObject(By.desc("Show roots")) ?: device.findObject(By.desc("显示根目录"))
                        ?: device.findObject(By.desc("Navigate up"))
                    roots?.click()
                    device.waitForIdle()
                    waitUntil("Downloads navigation") {
                        try {
                            (device.findObject(By.text("Downloads")) ?: device.findObject(By.text("下载")))?.let { it.click(); true } ?: false
                        } catch (_: StaleObjectException) { false }
                    }
                    device.waitForIdle()
                    document = device.wait(Until.findObject(By.text(sourceName)), 10000)
                }
                requireNotNull(document) { "Synthetic fixture is absent from document picker: $sourceName" }.click()
                waitUntil("normal document import") { model.screen.value.selected?.name == sourceName && !model.screen.value.busy }
                val state = model.screen.value
                assertNotNull("Configuration did not compile: ${state.diagnostics}", state.compiled)
                assertTrue("Synthetic profile did not import", state.selected?.name == sourceName)
                importedId = state.selected!!.id
                checks.put(JSONObject().put("check", "normal_import").put("passed", true))
                val needsConsent = VpnService.prepare(app) != null
                requireNotNull(device.wait(Until.findObject(By.text(sourceName)), 5000)).click()
                requireNotNull(device.wait(Until.findObject(By.text("配置管理")), 5000))
                device.pressBack()
                check(device.wait(Until.gone(By.text("兼容报告")), 5000))
                waitUntil("connect from home") {
                    try {
                        val bounds = device.findObject(By.text("连接"))?.visibleBounds
                        bounds != null && !bounds.isEmpty && device.click(bounds.centerX(), bounds.centerY())
                    } catch (_: StaleObjectException) { false }
                }
                if (needsConsent) {
                    assertTrue("Android VPN permission dialog did not appear", device.wait(Until.hasObject(By.pkg("com.android.vpndialogs")), 10000))
                    val approve = device.wait(Until.findObject(By.res("android:id/button1")), 5000)
                    assertNotNull("Cannot locate Android VPN consent button", approve)
                    approve!!.click()
                    waitUntil("VPN permission") { VpnService.prepare(app) == null }
                }
                awaitConnected()
                checks.put(JSONObject().put("check", "native_vpn_start").put("passed", true))
                verifyRunningNotification(app, sourceName, RoutingMode.RULE_BASED)
                verifyNotificationOpensHome(device)
                verifyProxyHealth(model, checks)
                checkTransferTotals(app, allow, httpPort, proxy = false)
                checks.put(JSONObject().put("check", "direct_speed_totals_and_notification").put("passed", true))

                probe(runId, "baseline-alpha", alpha, "http://$allow:$httpPort/probe/$runId", true, checks)
                probe(runId, "baseline-beta", beta, "http://$allow:$httpPort/probe/$runId", true, checks)
                probe(runId, "domain-reject", alpha, "http://$block:$httpPort/probe/$runId", false, checks)
                val source = model.screen.value.selected!!
                fun assertHit(pkg: String, host: String, rule: String, policy: String, exit: String, blocked: Boolean,
                              sourceLine: String? = null) {
                    val line = sourceLine?.let { text ->
                        source.text.lineSequence().indexOfFirst { it.trim() == text }.also { check(it >= 0) } + 1
                    }
                    waitUntil("traffic record $host ($rule, $exit)") {
                        CoreController.connections.value.any { rec ->
                            pkg in rec.packages && rec.uid == (if (pkg == alpha) alphaUid else betaUid) &&
                                rec.host == host && rec.port == httpPort && rec.rule == rule && rec.policy == policy &&
                                rec.routePath.lastOrNull() == exit && rec.blocked == blocked &&
                                (line == null || rec.ruleLocation?.let { it.source == source.name && it.line == line } == true)
                        }
                    }
                }
                assertHit(alpha, allow, "DOMAIN,$allow", "Selected route", "DIRECT", false, "DOMAIN,$allow,Selected route")
                assertHit(alpha, block, "DOMAIN,$block", "REJECT", "REJECT", true, "DOMAIN,$block,REJECT")
                val setHost = "set-$runId.bridge.test"
                probe(runId, "set-reject", alpha, "http://$setHost:$httpPort/probe/$runId", false, checks)
                assertHit(alpha, setHost, "DOMAIN,$setHost", "REJECT", "REJECT", true, "DOMAIN,$setHost")
                probe(runId, "cidr-reject", alpha, "http://192.0.2.1:$httpPort/probe/$runId", false, checks)
                assertHit(alpha, "192.0.2.1", "IP-CIDR,192.0.2.0/24", "REJECT", "REJECT", true, "IP-CIDR,192.0.2.0/24,REJECT")
                probe(runId, "final-reject", alpha, "http://198.51.100.10:$httpPort/probe/$runId", false, checks)
                assertHit(alpha, "198.51.100.10", "FINAL", "REJECT", "REJECT", true, "FINAL,REJECT")
                checks.put(JSONObject().put("check", "traffic_domain_set_cidr_final").put("passed", true))


                runBlocking { model.selectGroup("Selected route", "Controlled SS").join() }
                assertEquals("Controlled SS", model.screen.value.selected!!.overrides.selections["Selected route"])
                probe(runId, "ss-route", beta, "http://$allow:$httpPort/probe/$runId", true, checks)
                waitUntil("Shadowsocks connection attribution") {
                    CoreController.connections.value.any { beta in it.packages && (it.outbound == "Controlled SS" || "Controlled SS" in it.chain) }
                }
                assertHit(beta, allow, "DOMAIN,$allow", "Selected route", "Controlled SS", false, "DOMAIN,$allow,Selected route")
                checks.put(JSONObject().put("check", "ss_connection_attribution").put("passed", true))
                foregroundApp()
                inspectDashboardAndTraffic(device, app, allow)
                checks.put(JSONObject().put("check", "dashboard_and_traffic_ui").put("passed", true))

                checkTransferTotals(app, allow, httpPort, proxy = true)
                checkTotalsAfterHistoryEviction(allow, httpPort)
                checks.put(JSONObject().put("check", "proxied_totals_and_520_closed_connections").put("passed", true))
                model.disconnect()
                awaitStopped()
                verifyStoppedNotification(app)
                val last = CoreController.trafficStats.value
                assertTrue(last.hasSession && !last.running && last.partialBoot && last.sessionDownload > 0)
                val second = model.screen.value.selected!!.copy(id = java.util.UUID.randomUUID().toString(), name = "second-$sourceName")
                val store = ProfileStore(app)
                store.save(second)
                assertEquals(importedId, store.initial(null)?.id)
                assertEquals(second.id, store.initial(second.id)?.id)
                secondId = second.id
                runBlocking {
                    model.chooseProfile(second.id).join()
                    assertEquals(second.id, model.screen.value.selected?.id)
                    model.setAppPolicy(alpha, "Controlled SS").join()
                    model.setAppPolicy(beta, "REJECT").join()
                }
                assertEquals(second.id, store.initial(null)?.id)
                val latest = store.read(second.id)
                val refreshed = latest.copy(text = latest.text + "\n# newer saved revision")
                check(store.compareAndSave(latest, refreshed))
                foregroundApp()
                runBlocking {
                    model.connect().join()
                }
                awaitConnected()
                assertEquals(refreshed.text, model.screen.value.selected?.text)
                checks.put(JSONObject().put("check", "lazy_inventory_selection_and_reconnect").put("passed", true))
                awaitUsage("new session preserves reboot totals") {
                    val now = CoreController.trafficStats.value
                    now.running && now.sessionDownload < last.sessionDownload && now.bootDownload >= last.bootDownload
                }
                probe(runId, "app-alpha", alpha, "http://$allow:$httpPort/probe/$runId", true, checks)
                probe(runId, "app-beta", beta, "http://$allow:$httpPort/probe/$runId", false, checks)
                probe(runId, "app-over-domain", alpha, "http://$block:$httpPort/probe/$runId", true, checks)
                assertHit(alpha, block, "App · $alpha", "Controlled SS", "Controlled SS", false)
                assertHit(beta, allow, "App · $beta", "REJECT", "REJECT", true)
                checks.put(JSONObject().put("check", "distinct_app_policies").put("alphaUid", alphaUid).put("betaUid", betaUid).put("passed", true))
                verifyModeSwitches(model, runId, block, httpPort, checks)

                model.disconnect()
                awaitStopped()
                if (app.assets.list("geoip").orEmpty().contains("geoip-us.srs")) {
                    val assets = GeoipAssets(app)
                    val cached = assets.materialize("geoip-us.srs")
                    val original = cached.readBytes()
                    val timestamp = cached.lastModified() - 60_000
                    check(cached.setLastModified(timestamp))
                    val stored = cached.lastModified()
                    assertEquals(stored, assets.materialize(cached.name).lastModified())
                    cached.writeBytes(byteArrayOf(0))
                    assertArrayEquals(original, assets.materialize(cached.name).readBytes())
                    checks.put(JSONObject().put("check", "geoip_reuse_and_repair").put("passed", true))
                }
                probe(runId, "after-stop", beta, "http://10.0.2.2:$httpPort/probe/$runId", true, checks)
                report.put("passed", true)
            }
        } catch (error: Throwable) {
            report.put("failure", error.toString())
            runCatching { device.takeScreenshot(File(app.filesDir, "device-smoke-failure.png")) }
            runCatching { device.dumpWindowHierarchy(File(app.filesDir, "device-smoke-failure.xml")) }
            throw error
        } finally {
            CoreController.stop(app)
            runCatching { awaitStopped() }
            report.put("runtimeState", CoreController.state.value.toString())
            report.put("runtimeLogs", JSONArray(CoreController.logs.value.map { it.message }))
            File(app.filesDir, "device-smoke-result.json").writeText(report.toString(2))
            for (id in listOfNotNull(importedId, secondId)) File(app.noBackupFilesDir, "profiles/$id.enc").delete()
        }
    }

    private fun verifyProxyHealth(model: BridgeViewModel, checks: JSONArray) {
        val initial = model.screen.value.selected!!.overrides.selections
        CoreController.setPolicyVisible(true)
        try {
            waitUntil("end-to-end proxy health", 20_000) {
                val results = CoreController.proxyHealth.value
                results["Controlled SS"]?.status == ProbeStatus.REACHABLE &&
                    results["Slow SS"]?.status == ProbeStatus.TIMED_OUT &&
                    results["Denied HTTP"]?.status == ProbeStatus.FAILED
            }
            val health = CoreController.proxyHealth.value.getValue("Controlled SS")
            assertTrue("Missing successful latency", (health.latencyMs ?: -1L) >= 0)
            CoreController.retestProxy("Controlled SS")
            waitUntil("individual node retest") {
                val next = CoreController.proxyHealth.value["Controlled SS"]
                next?.status == ProbeStatus.REACHABLE && next.checkedAt!! > health.checkedAt!!
            }
            assertEquals("Testing proxies changed the selected exit", initial, model.screen.value.selected!!.overrides.selections)
            checks.put(JSONObject().put("check", "proxy_health_reachable_timeout_failure_and_retest").put("passed", true))
        } finally {
            CoreController.setPolicyVisible(false)
        }
    }

    private fun verifyModeSwitches(model: BridgeViewModel, runId: String, host: String, port: Int, checks: JSONArray) {
        fun switch(mode: RoutingMode, target: String? = null) {
            runBlocking { model.setRoutingMode(mode, target).join() }
            assertEquals(model.screen.value.message, mode, CoreController.state.value.mode)
            assertFalse(CoreController.state.value.reconnectRequired)
            assertEquals(mode, model.screen.value.selected!!.overrides.mode)
        }
        val url = "http://$host:$port/probe/$runId"
        switch(RoutingMode.DIRECT)
        probe(runId, "mode-direct", beta, url, true, checks)
        val priorIds = CoreController.connections.value.map { it.id }.toSet()
        val address = InetSocketAddress("10.0.2.2", port)
        Socket().use { tcp ->
            tcp.soTimeout = 8000
            tcp.connect(address, 5000)
            tcp.getOutputStream().write("HEAD /health/ok HTTP/1.1\r\nHost: smoke.bridge.test\r\n\r\n".toByteArray())
            val reader = tcp.getInputStream().bufferedReader()
            assertTrue(reader.readLine().contains("204"))
            while (!reader.readLine().isNullOrEmpty()) { /* consume response headers */ }
            DatagramSocket().use { udp ->
                udp.soTimeout = 5000
                val payload = "udp-$runId".toByteArray()
                udp.send(DatagramPacket(payload, payload.size, address))
                val reply = DatagramPacket(ByteArray(payload.size), payload.size)
                udp.receive(reply)
                assertArrayEquals(payload, reply.data)
                fun held() = CoreController.connections.value.filter {
                    it.id !in priorIds && it.port == port && !it.closed && it.outbound == "DIRECT"
                }
                waitUntil("open TCP and UDP flows") { held().map { it.network }.toSet().containsAll(listOf("tcp", "udp")) }
                val heldIds = held().map { it.id }
                switch(RoutingMode.GLOBAL, "Controlled SS")
                waitUntil("previous TCP and UDP flows closed") {
                    heldIds.all { id -> CoreController.connections.value.any { it.id == id && it.closed } }
                }
                try { assertEquals(-1, reader.read()) } catch (_: SocketException) { /* native close may send RST */ }
            }
        }
        probe(runId, "mode-global", beta, url, true, checks)
        waitUntil("global target egress") {
            CoreController.connections.value.any { beta in it.packages && it.host == host && it.rule == "全局代理" && it.routePath.lastOrNull() == "Controlled SS" }
        }
        switch(RoutingMode.RULE_BASED)
        probe(runId, "mode-rule-reject", beta, url, false, checks)
        checks.put(JSONObject().put("check", "mode_switch_closes_tcp_udp").put("passed", true))
    }

    private fun probe(runId: String, suffix: String, packageName: String, url: String, expected: Boolean, checks: JSONArray) {
        val id = "$runId-$suffix"
        // A finishing probe can still receive onNewIntent for the next request. Start a fresh test process.
        val command = "am start -S -W -n $packageName/dev.surgebridge.probe.ProbeActivity --es requestId $id --es url $url"
        val launched = device.executeShellCommand(command)
        check(!launched.contains("Error:")) { "Cannot launch probe: $launched" }
        var result: JSONObject? = null
        waitUntil("probe $suffix", 20000) {
            val text = device.executeShellCommand("run-as $packageName cat files/$id.json").trim()
            if (text.startsWith("{")) result = JSONObject(text)
            result != null
        }
        val record = result!!.put("check", suffix).put("expectedSuccess", expected)
        checks.put(record)
        assertTrue("Probe failed DNS resolution: $record", record.getBoolean("dnsResolved"))
        assertEquals("Unexpected HTTP result: $record", expected, record.getBoolean("success"))
        if (expected) assertEquals("bridge-probe-ok:$id:$packageName", record.getString("body"))
        assertEquals(packageName, record.getString("packageName"))
        assertEquals(id, record.getString("requestId"))
        assertEquals("VPN should remain active during probes", if (suffix == "after-stop") CoreController.Status.STOPPED else CoreController.Status.RUNNING, CoreController.state.value.status)
    }
    private fun foregroundApp() {
        device.executeShellCommand("am start -W -n dev.surgebridge.app/.MainActivity --activity-reorder-to-front")
        assertTrue("Main application is not foreground", device.wait(Until.hasObject(By.pkg("dev.surgebridge.app")), 10000))
        device.waitForIdle()
    }
    private fun awaitConnected() = waitUntil("VPN running", 30000) {
        check(CoreController.state.value.status != CoreController.Status.ERROR) { "Native VPN failed: ${CoreController.state.value.message}" }
        CoreController.state.value.status == CoreController.Status.RUNNING
    }
    private fun awaitStopped() = waitUntil("VPN stopped", 15000) { CoreController.state.value.status == CoreController.Status.STOPPED }
    private fun waitUntil(description: String, timeout: Long = 15000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() >= deadline) error("Timed out waiting for $description; runtime=${CoreController.state.value}")
            SystemClock.sleep(100)
        }
    }
}
