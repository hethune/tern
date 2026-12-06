package dev.surgebridge.app

import android.content.Context
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File

/** Exercise the same screens and filters a user reaches from the bottom navigation. */
internal fun inspectDashboardAndTraffic(device: UiDevice, context: Context, host: String) {
    fun row(text: String) = requireNotNull(device.wait(Until.findObject(By.text(text)), 8_000)) {
        "Expected dashboard or inspector control: $text"
    }
    row("策略").click()
    row("规则分流")
    row("测试全部")
    row("Controlled SS").click()
    row("重新测试")
    row("关闭").click()
    check(device.wait(Until.gone(By.text("重新测试")), 5000))
    device.waitForIdle()
    device.takeScreenshot(File(context.filesDir, "dashboard-policy.png"))
    row("流量").click()
    row("最近连接")
    row("活跃连接").click()
    row("最近连接").click()
    row("按主机").click()
    row("所有主机 ▾").click()
    row(host).click()
    row(host).click()
    row("连接详情")
    device.pressBack()
    row("按应用").click()
    row("所有应用 ▾")
    device.waitForIdle()
    device.takeScreenshot(File(context.filesDir, "dashboard-traffic.png"))
    row("运行日志").click()
    row("返回流量").click()
    row("最近连接")
}
