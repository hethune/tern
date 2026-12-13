package dev.surgebridge.app

import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.surgebridge.app.data.ProfileStore
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.Severity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** USB acceptance test. Inputs are staged in the installed debug app's private cache. */
@RunWith(AndroidJUnit4::class)
class PhoneRoutingTest {
    @Test fun importAndRoute() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val id = requireNotNull(args.getString("runId")).also { require(it.matches(Regex("[a-f0-9]{12}"))) }
        val port = requireNotNull(args.getString("originPort")).toInt().also { require(it in 1024..65535) }
        val app = inst.targetContext
        val device = UiDevice.getInstance(inst)
        fun status(message: String) = inst.sendStatus(0, Bundle().apply { putString("phoneCheck", message) })
        val staged = listOf("actual", "controlled").map { File(app.cacheDir, "$id-$it.conf") }
        val created = mutableListOf<String>()
        fun await(label: String, check: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 30000
            while (!check()) {
                check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $label" }
                SystemClock.sleep(100)
            }
        }
        fun probe(label: String, flavor: String, hostname: String, success: Boolean) {
            val pkg = "dev.surgebridge.probe.$flavor"
            val request = "$id-$label"
            device.executeShellCommand("am start -W -n $pkg/dev.surgebridge.probe.ProbeActivity --es requestId $request --es url http://$hostname:$port/probe/$id")
            var reply: JSONObject? = null
            await(label) {
                val text = device.executeShellCommand("run-as $pkg cat files/$request.json").trim()
                if (text.startsWith("{")) reply = JSONObject(text)
                reply != null
            }
            val record = requireNotNull(reply)
            check(record.getBoolean("dnsResolved")) { "$label DNS failed" }
            check(record.getBoolean("success") == success) { "$label unexpected HTTP result: " + record.optString("error") }
            if (success) check(record.getString("body") == "bridge-probe-ok:$request:$pkg")
            status("$label passed")
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                lateinit var vm: BridgeViewModel
                scene.onActivity {
                    it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    vm = ViewModelProvider(it)[BridgeViewModel::class.java]
                }
                scene.onActivity { vm.loadApps() }
                await("probe discovery") { !vm.screen.value.busy && vm.screen.value.apps.count { it.packageName in setOf("dev.surgebridge.probe.alpha","dev.surgebridge.probe.beta") } == 2 }
                fun import(file: File) {
                    val previous = ProfileStore(app).list().map { it.id }.toSet()
                    runBlocking { vm.importFile(Uri.fromFile(file)).join() }
                    val selected = requireNotNull(vm.screen.value.selected)
                    check(selected.id !in previous) { "Import failed" }
                    created.add(selected.id)
                }
                import(staged[0])
                val actual = vm.screen.value
                val errors = actual.diagnostics.filter { it.severity == Severity.ERROR }.groupingBy { it.code }.eachCount()
                status("actual profile: nodes=" + actual.profile?.proxies?.size + " groups=" + actual.profile?.groups?.size + " rules=" + actual.profile?.rules?.size + " runnable=" + (actual.compiled != null) + " errors=" + errors)

                val blocked = "block-$id.bridge.test"
                val allowed = "allow-$id.bridge.test"
                check(actual.compiled != null) { "Supplied profile has unresolved errors" }
                val original = requireNotNull(actual.selected)
                val profileName = requireNotNull(args.getString("profileName"))
                val store = ProfileStore(app)
                // Keep a named copy with the imported settings; all route overrides use a separate temporary profile.
                if (store.list().none { it.id != original.id && it.name == profileName && it.text == original.text }) {
                    store.save(original.copy(id = java.util.UUID.randomUUID().toString(), name = profileName))
                }
                val needsConsent = VpnService.prepare(app) != null
                if (needsConsent) {
                    scene.onActivity { it.startActivityForResult(VpnService.prepare(it), 743) }
                    val confirm = requireNotNull(device.wait(Until.findObject(By.res("android:id/button1")), 15000)) { "VPN consent is required on the handset" }
                    confirm.click()
                    await("VPN consent") { VpnService.prepare(app) == null }
                }
                fun start() {
                    device.executeShellCommand("am start -W --activity-reorder-to-front -n dev.surgebridge.app/.MainActivity")
                    runBlocking { vm.connect().join() }
                    check(vm.screen.value.message.isBlank() || CoreController.state.value.status != CoreController.Status.STOPPED) { "Configuration rejected at startup" }
                    await("VPN running") {
                        check(CoreController.state.value.status != CoreController.Status.ERROR) { "VPN startup failed" }
                        CoreController.state.value.status == CoreController.Status.RUNNING
                    }
                }
                fun stop() {
                    vm.disconnect()
                    await("VPN stopped") { CoreController.state.value.status == CoreController.Status.STOPPED }
                }
                val realNodes = requireNotNull(actual.profile).proxies
                val testPackage = "dev.surgebridge.probe.alpha"
                fun liveCheck(suffix: String): Pair<Boolean, Boolean> {
                    val request = "$id-$suffix"
                    val oldConnections = CoreController.connections.value.map { it.id }.toSet()
                    device.executeShellCommand("am start -W -n $testPackage/dev.surgebridge.probe.ProbeActivity --es requestId $request --es url https://www.gstatic.com/generate_204")
                    var result: JSONObject? = null
                    await("HTTPS response") {
                        val text = device.executeShellCommand("run-as $testPackage cat files/$request.json").trim()
                        if (text.startsWith("{")) result = JSONObject(text)
                        result != null
                    }
                    val response = requireNotNull(result)
                    fun matched() = CoreController.connections.value.filter {
                        it.id !in oldConnections && testPackage in it.packages &&
                            (it.domain == "www.gstatic.com" || it.destination.startsWith("www.gstatic.com:"))
                    }
                    if (response.optBoolean("success")) await("HTTPS egress attribution") { matched().isNotEmpty() }
                    val records = matched()
                    val ss = records.any { record -> realNodes.any { it.protocol == "ss" && (it.name == record.outbound || it.name in record.chain) } }
                    status("actual-$suffix DNS=" + response.optBoolean("dnsResolved") + " HTTP=" + response.optInt("status", -1) + " SS=" + ss)
                    return response.optBoolean("success") to ss
                }
                start()
                status("actual VPN running")
                val (ok, viaSS) = liveCheck("profile-rules")
                stop()
                var proven = ok && viaSS
                for ((i, node) in realNodes.filter { it.protocol == "ss" }.withIndex()) {
                    if (proven) break
                    runBlocking { vm.setAppPolicy(testPackage, node.name).join() }
                    start()
                    val (reachable, used) = liveCheck("node-" + (i + 1))
                    stop()
                    proven = reachable && used
                }
                status("actual authenticated SS verified=" + proven)
                import(staged[1])
                val fixture = requireNotNull(vm.screen.value.profile)
                check(vm.screen.value.compiled != null)
                start()
                probe("direct", "alpha", allowed, true)
                probe("domain-denied", "alpha", blocked, false)
                runBlocking { vm.selectGroup(fixture.groups.single().name, fixture.proxies.single().name).join() }
                probe("ss", "beta", allowed, true)
                stop()
                runBlocking {
                    vm.setAppPolicy("dev.surgebridge.probe.alpha", fixture.proxies.single().name).join()
                    vm.setAppPolicy("dev.surgebridge.probe.beta", "REJECT").join()
                }
                start()
                probe("app-ss", "alpha", blocked, true)
                probe("app-denied", "beta", allowed, false)
                stop()
                check(proven) { "No authenticated Shadowsocks connection succeeded" }
            }
        } finally {
            CoreController.stop(app)
            staged.forEach { it.delete() }
            created.forEach { File(app.noBackupFilesDir,"profiles/$it.enc").delete() }
        }
    }
}
