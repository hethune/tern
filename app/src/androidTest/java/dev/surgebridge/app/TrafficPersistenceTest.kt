package dev.surgebridge.app

import androidx.test.uiautomator.UiDevice
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.surgebridge.app.runtime.CoreController
import org.junit.Test
import org.junit.runner.RunWith

/** Host starts a new test process before and after rebooting the disposable emulator. */
@RunWith(AndroidJUnit4::class)
class TrafficPersistenceTest {
    @Test fun savedAcrossProcessAndResetAcrossBoot() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        require(device.executeShellCommand("getprop ro.kernel.qemu").trim() == "1")
        val args = InstrumentationRegistry.getArguments()
        val rebooted = requireNotNull(args.getString("rebooted")).toBooleanStrict()
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            lateinit var vm: BridgeViewModel
            scene.onActivity { vm = ViewModelProvider(it)[BridgeViewModel::class.java] }
            awaitUsage("traffic checkpoint loaded") {
                val totals = CoreController.trafficStats.value
                !vm.screen.value.busy && !totals.running && if (rebooted) {
                    !totals.partialBoot && totals.bootUpload == 0L && totals.bootDownload == 0L
                } else {
                    totals.partialBoot && totals.hasSession && totals.sessionDownload > 0 &&
                        totals.bootUpload > totals.sessionUpload && totals.bootDownload > totals.sessionDownload
                }
            }
        }
    }
}
