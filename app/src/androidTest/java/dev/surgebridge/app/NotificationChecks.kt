package dev.surgebridge.app

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.surgebridge.core.RoutingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue

/** Inspect the copy Android has accepted for this package's foreground-service notification. */
private fun vpnNotifications(context: Context): List<Notification> =
    context.getSystemService(NotificationManager::class.java).activeNotifications
        .map { it.notification }.filter { it.channelId == "proxy_connection" }

private fun waitForVpnNotification(context: Context, description: String, accepts: (Notification) -> Boolean): Notification {
    val deadline = SystemClock.elapsedRealtime() + 15_000L
    while (SystemClock.elapsedRealtime() < deadline) {
        vpnNotifications(context).singleOrNull()?.let { if (accepts(it)) return it }
        SystemClock.sleep(100)
    }
    throw AssertionError("Missing VPN notification with $description")
}

internal fun verifyRunningNotification(context: Context, profile: String, mode: RoutingMode) {
    val n = waitForVpnNotification(context, "confirmed profile and mode") {
        val expanded = it.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        expanded.contains(profile) && expanded.contains(mode.displayName)
    }
    val compact = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    assertEquals(context.getString(R.string.app_name), n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    assertEquals(R.drawable.ic_tern, n.smallIcon.resId)
    val expanded = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    assertTrue("Missing compact download/upload speeds", compact.startsWith("↓ ") && "↑ " in compact)
    assertTrue("Expanded notification lost live speeds", expanded.startsWith(compact))
    assertTrue("Expanded notification lost session totals", expanded.lineSequence().any {
        it.startsWith("本次连接") && "↓ " in it && "↑ " in it
    })
    assertTrue("Speed ticks must remain silent", n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    assertTrue("Notification must stay ongoing while VPN is active", n.flags and Notification.FLAG_ONGOING_EVENT != 0)
    assertNotNull("Missing homepage action", n.contentIntent)
    assertEquals("断开", n.actions.single().title)
}

internal fun verifyNotificationRates(context: Context, active: Boolean) {
    val idleRate = formatTrafficBytes(0) + "/s"
    waitForVpnNotification(context, if (active) "measured transfer speed" else "idle speeds") {
        val text = it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val rates = text.removePrefix("↓ ").split('↑').map { rate -> rate.trim() }
        rates.size == 2 && rates.all { rate -> rate.endsWith("/s") } &&
            rates.any { rate -> rate != idleRate } == active
    }
}

internal fun verifyNotificationOpensHome(device: UiDevice) {
    // Start in the inspector so tapping the system shade must navigate an existing activity.
    requireNotNull(device.wait(Until.findObject(By.text("流量")), 5_000)).click()
    check(device.wait(Until.hasObject(By.text("最近连接")), 5_000))
    check(device.openNotification())
    val speeds = By.pkg("com.android.systemui").textContains("↓ ")
    val deadline = SystemClock.elapsedRealtime() + 8_000
    var tapped = false
    while (!tapped && SystemClock.elapsedRealtime() < deadline) {
        val label = device.wait(Until.findObject(speeds), 500) ?: continue
        try {
            // The next speed tick can replace SystemUI's accessibility node.
            val point = label.visibleCenter
            tapped = device.click(point.x, point.y)
        } catch (_: StaleObjectException) { }
    }
    check(tapped) { "Missing speed text in system shade" }
    check(device.wait(Until.hasObject(By.text("断开连接")), 8_000)) { "Notification did not open the running VPN homepage" }
    check(device.wait(Until.hasObject(By.text("路由策略")), 5_000)) { "Homepage mode controls are missing" }
}

internal fun verifyStoppedNotification(context: Context) {
    val deadline = SystemClock.elapsedRealtime() + 8_000L
    do {
        if (vpnNotifications(context).isEmpty()) return
        SystemClock.sleep(100)
    } while (SystemClock.elapsedRealtime() < deadline)
    throw AssertionError("VPN notification remained after disconnect")
}
