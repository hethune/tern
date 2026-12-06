package dev.surgebridge.app

import android.content.Context
import android.os.SystemClock
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File

/** Exercise the same screens and filters a user reaches from the bottom navigation. */
internal fun inspectDashboardAndTraffic(device: UiDevice, context: Context, host: String) {
    fun row(text: String) = requireNotNull(device.wait(Until.findObject(By.text(text)), 8_000)) {
        "Expected dashboard or inspector control: $text"
    }
    device.tapLabel("首页")
    row("规则分流")
    row("测试全部")
    device.tapLabel("Controlled SS")
    row("重新测试")
    device.tapLabel("关闭")
    check(device.wait(Until.gone(By.text("重新测试")), 5000))
    device.waitForIdle()
    device.takeScreenshot(File(context.filesDir, "dashboard-policy.png"))
    device.tapLabel("流量")
    row("最近连接")
    row("本次连接")
    row("下载")
    row("上传")
    device.tapLabel("活跃连接")
    device.tapLabel("最近连接")
    device.tapLabel("按主机")
    device.tapLabel("所有主机 ▾")
    device.tapLabel(host)
    device.tapLabel(host)
    row("连接详情")
    device.pressBack()
    device.tapLabel("按应用")
    row("所有应用 ▾")
    device.waitForIdle()
    device.takeScreenshot(File(context.filesDir, "dashboard-traffic.png"))
    device.tapLabel("运行日志")
    device.tapLabel("返回流量")
    row("最近连接")
}

/** Compose can publish a new semantics node between a lookup and the tap. */
internal fun UiDevice.tapLabel(label: String) {
    val deadline = SystemClock.elapsedRealtime() + 8000
    while (SystemClock.elapsedRealtime() < deadline) {
        val node = wait(Until.findObject(By.text(label)), 500) ?: continue
        try {
            val center = node.visibleCenter
            if (click(center.x, center.y)) return
        } catch (_: StaleObjectException) {
            // Re-query the current layout.
        }
    }
    error("Control unavailable: $label")
}
