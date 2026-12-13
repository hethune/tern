package dev.surgebridge.app

import android.net.VpnService
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.surgebridge.app.data.ProfileStore
import dev.surgebridge.app.data.SavedProfile
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.RoutingMode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

/** Opt-in USB test with the alpha probe installed and VPN permission granted.
 * All edits target a temporary copy; responses originate on this device's loopback.
 */
@RunWith(AndroidJUnit4::class)
class SearchRuleEditTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val pkg = "dev.surgebridge.probe.alpha"

    private fun until(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $label" }
            SystemClock.sleep(100)
        }
    }

    private fun search(text: String) {
        val input = requireNotNull(device.wait(Until.findObject(By.clazz("android.widget.EditText")), 8_000))
        input.text = text
        if (device.executeShellCommand("dumpsys input_method").contains("mInputShown=true")) device.pressBack()
    }

    private fun foreground() {
        device.executeShellCommand("am start -W --activity-reorder-to-front -n dev.surgebridge.app/.MainActivity")
    }

    private fun request(host: String, port: Int, policy: String): CoreController.ConnectionRecord {
        val before = CoreController.connections.value.map { it.id }.toSet()
        val id = UUID.randomUUID().toString()
        val output = "files/$id.json"
        device.executeShellCommand("am start -W -n $pkg/dev.surgebridge.probe.ProbeActivity --es requestId $id --es url http://$host:$port/probe/$id")
        try {
            var result = ""
            until("probe response") {
                result = device.executeShellCommand("run-as $pkg cat $output").trim()
                result.startsWith("{")
            }
            val reply = JSONObject(result)
            check(reply.getBoolean("dnsResolved"))
            check(reply.getBoolean("success") == (policy == "DIRECT")) { "Unexpected HTTP result for $policy" }
            if (policy == "DIRECT") check(reply.getString("body") == id)
            fun hit() = CoreController.connections.value.firstOrNull {
                it.id !in before && pkg in it.packages && it.host == host && it.policy == policy && it.blocked == (policy == "REJECT")
            }
            until("new $policy route for probe") { hit() != null }
            return requireNotNull(hit())
        } finally {
            device.executeShellCommand("run-as $pkg rm -f $output")
            foreground()
        }
    }

    @Test fun editFromSearchAndVerifyNewConnections() {
        require(InstrumentationRegistry.getArguments().getString("editRules") == "true")
        check(VpnService.prepare(app) == null)
        app.packageManager.getApplicationInfo(pkg, 0)
        val parent = "edit-${UUID.randomUUID()}.bridge.test"
        val host = "www.$parent"
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val origin = thread(isDaemon = true, name = "rule-test-origin") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use {
                    it.soTimeout = 5_000
                    val reader = it.getInputStream().bufferedReader()
                    val id = reader.readLine()?.substringAfter("/probe/")?.substringBefore(' ') ?: return@use
                    while (!reader.readLine().isNullOrEmpty()) { /* request headers */ }
                    it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${id.length}\r\nConnection: close\r\n\r\n$id".toByteArray())
                }
            }
        }
        val store = ProfileStore(app)
        val automation = Configurator.getInstance()
        val originalIdleTimeout = automation.waitForIdleTimeout
        automation.waitForIdleTimeout = 500
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                lateinit var vm: BridgeViewModel
                scene.onActivity { vm = ViewModelProvider(it)[BridgeViewModel::class.java] }
                scene.onActivity { vm.loadApps() }
                until("profile list loaded") { !vm.screen.value.busy && vm.screen.value.apps.any { it.packageName == pkg } }
                val original = vm.screen.value.selected
                // Preserve the user's routing for unrelated traffic while testing on a handset.
                val base = original ?: SavedProfile(name = "local", text = "[Rule]\nFINAL,DIRECT")
                fun prependRule(text: String, section: String, entry: String): String {
                    val match = Regex("(?im)^\\[${Regex.escape(section)}\\][ \\t]*\\r?$").find(text)
                    return if (match == null) "$text\n[$section]\n$entry\n" else text.replaceRange(match.range, "[$section]\n$entry")
                }
                val fixture = base.copy(id = UUID.randomUUID().toString(), name = "Tern rule test",
                    text = prependRule(prependRule(base.text,"Host","$host = 127.0.0.1"),"Rule","DOMAIN,$host,DIRECT"),
                    overrides = base.overrides.copy(apps = base.overrides.apps.filterNot { it.packageName == pkg },
                        domains = emptyList(), mode = RoutingMode.RULE_BASED))
                fun start() {
                    runBlocking { vm.connect().join() }
                    until("running test VPN") { CoreController.state.value.status == CoreController.Status.RUNNING }
                }
                fun stop() {
                    if (CoreController.state.value.status != CoreController.Status.STOPPED) {
                        vm.disconnect()
                        until("stopped test VPN") { CoreController.state.value.status == CoreController.Status.STOPPED }
                    }
                }
                fun edit(policy: String) {
                    device.tapLabel("选择出口")
                    device.tapLabel(policy)
                    device.tapLabel("保存并应用")
                    until("rule persisted and active") {
                        val o = vm.screen.value.selected?.overrides
                        !vm.screen.value.busy && CoreController.state.value.status == CoreController.Status.RUNNING &&
                            (if (policy == "DIRECT") o?.apps?.any { it.packageName == pkg && it.policy == policy } == true
                            else o?.domains?.any { it.host == host && it.policy == policy } == true)
                    }
                }
                try {
                    stop()
                    store.save(fixture)
                    runBlocking { vm.chooseProfile(fixture.id).join() }
                    start()
                    val initial = request(host, server.localPort, "DIRECT")
                    device.tapLabel("流量")
                    search("https://$host/path?q=abc")
                    device.tapLabel(host)
                    device.tapLabel("改这个域名")
                    edit("REJECT")
                    val rejected = request(host, server.localPort, "REJECT")
                    check(CoreController.connections.value.any { it.id == initial.id && it.policy == "DIRECT" })
                    val persisted = store.read(fixture.id)
                    runBlocking { vm.setDomainPolicy(host, false, "missing-$host", fixture.id).join() }
                    check(store.read(fixture.id) == persisted)
                    check(CoreController.state.value.status == CoreController.Status.RUNNING)
                    device.tapLabel("App")
                    search(pkg)
                    device.tapLabel("改分流")
                    edit("DIRECT")
                    val allowed = request(host, server.localPort, "DIRECT")
                    check(allowed.rule.contains(pkg) && allowed.rule != rejected.rule)
                    stop()
                    runBlocking { vm.chooseProfile(fixture.id).join() }
                    start()
                    check(request(host, server.localPort, "DIRECT").rule == allowed.rule)
                    device.tapLabel("App")
                    search(pkg)
                    device.tapLabel("改分流")
                    device.tapLabel("移除规则")
                    until("App override removed") { vm.screen.value.selected?.overrides?.apps?.none { it.packageName == pkg } == true }
                    check(request(host, server.localPort, "REJECT").rule == rejected.rule)
                    runBlocking { vm.setDomainPolicy(parent, true, "DIRECT", fixture.id).join() }
                    check(request(host, server.localPort, "DIRECT").rule.contains("DOMAIN-SUFFIX,$parent"))
                    runBlocking { vm.setDomainPolicy(host, false, "REJECT", fixture.id).join() }
                    check(request(host, server.localPort, "REJECT").rule == rejected.rule)
                    runBlocking { vm.setDomainPolicy(parent, true, null, fixture.id).join() }
                    runBlocking { vm.setDomainPolicy(host, false, null, fixture.id).join() }
                    check(request(host, server.localPort, "DIRECT").rule == initial.rule)
                } finally {
                    stop()
                    File(app.noBackupFilesDir, "profiles/${fixture.id}.enc").delete()
                    if (original != null) runBlocking { vm.chooseProfile(original.id).join() }
                }
            }
        } finally {
            automation.waitForIdleTimeout = originalIdleTimeout
            server.close()
            origin.join(2_000)
        }
    }
}
