package dev.surgebridge.app

import android.content.Intent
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
import dev.surgebridge.app.runtime.CoreController
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in UI acceptance with a previously authorized, installed profile and public Chrome request. */
@RunWith(AndroidJUnit4::class)
class PixelTrafficUiTest {
    @Test fun verifySavedProfileAndNotification() {
        require(InstrumentationRegistry.getArguments().getString("phoneUi") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val device = UiDevice.getInstance(inst)
        fun report(message: String) = inst.sendStatus(0, Bundle().apply { putString("check", message) })
        fun row(label: String) = requireNotNull(device.wait(Until.findObject(By.text(label)), 8000)) { "Missing control $label" }
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            lateinit var model: BridgeViewModel
            scene.onActivity { model = ViewModelProvider(it)[BridgeViewModel::class.java] }
            awaitUsage("saved profile") { model.screen.value.selected != null && !model.screen.value.busy }
            val profile = requireNotNull(model.screen.value.selected)
            require(VpnService.prepare(app) == null)
            if (CoreController.state.value.status != CoreController.Status.RUNNING) runBlocking { model.connect().join() }
            try {
                awaitUsage("VPN") { CoreController.state.value.status == CoreController.Status.RUNNING }
                device.tapLabel(profile.name)
                row("配置管理")
                device.pressBack()
                device.tapLabel("测试全部")
                awaitUsage("proxy health") { CoreController.proxyHealth.value.values.any { it.checkedAt != null } }
                verifyRunningNotification(app, profile.name, profile.overrides.mode)
                verifyNotificationOpensHome(device)
                report("profile management, proxy health, and notification-to-home passed")
                val base = CoreController.trafficStats.value
                val search = Uri.parse("https://www.google.com/search?q=Android+Developers&sb_test=" + System.currentTimeMillis())
                app.startActivity(Intent(Intent.ACTION_VIEW, search).setPackage("com.android.chrome").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                verifyNotificationRates(app, true)
                awaitUsage("fresh Chrome download in native accounting") {
                    val stats = CoreController.trafficStats.value
                    stats.sessionDownload > base.sessionDownload && stats.sessionUpload > base.sessionUpload &&
                        CoreController.connections.value.any { "com.android.chrome" in it.packages && it.host.endsWith("google.com") && it.download > 0 }
                }
                val stats = CoreController.trafficStats.value
                report("measured Google transfer: uploadDelta=" + (stats.sessionUpload - base.sessionUpload) +
                    ", downloadDelta=" + (stats.sessionDownload - base.sessionDownload))
                device.executeShellCommand("am start -W --activity-reorder-to-front -n dev.surgebridge.app/.MainActivity")
                device.tapLabel("流量")
                row("本次连接")
                row(if (stats.partialBoot) "自启用统计以来" else "本次开机以来")
                device.tapLabel("按主机")
                val searchField = requireNotNull(device.wait(Until.findObject(By.clazz("android.widget.EditText")), 6000))
                searchField.text = "google.com"
                awaitUsage("totals remain visible with filtered traffic") { device.hasObject(By.text("本次连接")) }
                device.pressBack()
                report("traffic session/boot rows visible during host filtering")
            } finally {
                model.disconnect()
                awaitUsage("clean disconnect") { CoreController.state.value.status == CoreController.Status.STOPPED }
                verifyStoppedNotification(app)
            }
        }
    }
}
