package dev.surgebridge.app

import android.content.Context
import android.os.SystemClock
import dev.surgebridge.app.runtime.CoreController
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue

/** Real TCP connections through the same VPN as ordinary applications. */
internal fun checkTransferTotals(context: Context, host: String, port: Int, proxy: Boolean) {
    val start = CoreController.trafficStats.value
    val up = (if (proxy) 96 else 16) * 1024
    val down = (if (proxy) 16 else 96) * 1024
    val path = if (proxy) "upload" else "download"
    val network = Executors.newSingleThreadExecutor()
    try {
        val traffic = network.submit {
            repeat(24) {
                transfer(host, port, path, up, down)
                SystemClock.sleep(120)
            }
        }
        verifyNotificationRates(context, active = true)
        traffic.get(25, TimeUnit.SECONDS)
    } finally {
        network.shutdownNow()
    }
    awaitUsage("directional native byte totals") {
        val now = CoreController.trafficStats.value
        now.running && now.sessionDownload >= start.sessionDownload + 24L * down &&
            now.sessionUpload >= start.sessionUpload + 24L * up &&
            now.bootDownload >= start.bootDownload + 24L * down && now.bootUpload >= start.bootUpload + 24L * up
    }
    verifyNotificationRates(context, active = false)
}

internal fun checkTotalsAfterHistoryEviction(host: String, port: Int) {
    val before = CoreController.trafficStats.value
    val pool = Executors.newFixedThreadPool(4)
    try {
        (0 until 4).map { pool.submit { repeat(130) { transfer(host, port, "small", 32, 64) } } }
            .forEach { it.get(90, TimeUnit.SECONDS) }
    } finally {
        pool.shutdownNow()
    }
    awaitUsage("aggregate after inspector eviction") {
        val now = CoreController.trafficStats.value
        val rows = CoreController.connections.value
        rows.count { it.closed } == 500 && now.sessionUpload >= before.sessionUpload + 520L * 32 &&
            now.sessionDownload >= before.sessionDownload + 520L * 64 && now.sessionDownload > rows.sumOf { it.download }
    }
}

private fun transfer(host: String, port: Int, path: String, upload: Int, download: Int) {
    Socket().use { socket ->
        socket.soTimeout = 5000
        socket.connect(InetSocketAddress(host, port), 5000)
        val output = socket.getOutputStream()
        output.write(("POST /traffic/$path HTTP/1.1\r\nHost: $host\r\nContent-Length: $upload\r\nConnection: close\r\n\r\n").toByteArray())
        output.write(ByteArray(upload) { 'u'.code.toByte() })
        val response = socket.getInputStream().readBytes().toString(Charsets.US_ASCII)
        check(response.startsWith("HTTP/1.1 200") && response.substringAfter("\r\n\r\n") == "d".repeat(download)) {
            "Controlled transfer failed for $path"
        }
    }
}

internal fun awaitUsage(label: String, test: () -> Boolean) {
    val deadline = SystemClock.elapsedRealtime() + 15000
    while (!test()) {
        assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < deadline)
        SystemClock.sleep(100)
    }
}
