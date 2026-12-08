package dev.surgebridge.app.runtime

import org.junit.Assert.*
import org.junit.Test

class TrafficAccountingTest {
    private class Store(override var boot: Int = 12) : TrafficStore {
        var saved: TrafficCheckpoint? = null
        var writes = 0
        override fun load() = saved
        override fun save(checkpoint: TrafficCheckpoint): Boolean {
            writes++
            saved = checkpoint
            return true
        }
    }

    private val store = Store()
    private var clock = 50_000L
    private fun open() = TrafficAccounting { clock }.apply { initialize { store } }

    @Test fun elapsedTimeRatesUseAggregateCountersAndRecoverFromUnavailableSamples() {
        val meter = open()
        meter.begin(1)
        meter.sample(1, 40, 880)
        assertNull(meter.stats.value.downloadBytesPerSecond)
        clock += 2_000
        meter.sample(1, 1040, 3880)
        assertEquals(500L, meter.stats.value.uploadBytesPerSecond)
        assertEquals(1500L, meter.stats.value.downloadBytesPerSecond)
        clock += 1_000
        meter.sample(1, 1040, 3880)
        assertEquals(0L, meter.stats.value.downloadBytesPerSecond)
        meter.unavailable(1)
        assertNull(meter.stats.value.downloadBytesPerSecond)
        clock += 1_000
        meter.sample(1, 1040, 3890)
        assertNull(meter.stats.value.downloadBytesPerSecond)
        // Duplicate snapshots and transient dips never subtract bytes or bill them again.
        meter.sample(1, 900, 3770)
        clock += 1_000
        meter.sample(1, 1045, 3900)
        assertEquals(10L, meter.stats.value.downloadBytesPerSecond)
        assertEquals(3900L, meter.stats.value.bootDownload)
    }

    @Test fun processRecoveryRestoresCheckpointsAndNewSessionsCannotDoubleCount() {
        val first = open()
        assertTrue(first.stats.value.partialBoot)
        first.begin(1)
        clock += 4900
        first.sample(1, 80, 120)
        assertEquals(0L, store.saved!!.sessionDownload)
        clock += 101
        first.sample(1, 80, 120)
        assertEquals(120L, store.saved!!.sessionDownload)
        val persistedWrites = store.writes
        clock += 6000
        first.sample(1, 80, 120)
        assertEquals(persistedWrites, store.writes)

        val restarted = open()
        assertFalse(restarted.stats.value.running)
        assertEquals(120L, restarted.stats.value.sessionDownload)
        restarted.begin(2)
        assertEquals(0L, restarted.stats.value.sessionDownload)
        restarted.sample(2, 15, 22)
        restarted.sample(1, 7777, 8888)
        restarted.end(1)
        assertTrue(restarted.stats.value.running)
        restarted.end(2)
        assertEquals(15L, store.saved!!.sessionUpload)
        assertEquals(95L, store.saved!!.bootUpload)
        assertEquals(142L, open().stats.value.bootDownload)
    }

    @Test fun firstBootIsPartialAndSubsequentBootResetsOnlyBootTotals() {
        val first = open()
        first.begin(1)
        first.sample(1, 12, 13)
        first.end(1)
        assertTrue(open().stats.value.partialBoot)
        store.boot++
        val next = open()
        assertFalse(next.stats.value.partialBoot)
        assertEquals(0L, next.stats.value.bootUpload)
        assertTrue(next.stats.value.hasSession)
        assertEquals(13L, next.stats.value.sessionDownload)
        next.begin(2)
        next.sample(2, 3, 7)
        next.end(2)
        assertEquals(7L, open().stats.value.bootDownload)
    }

    @Test fun hotReloadContinuesOneSessionAcrossIndependentNativeCounters() {
        val meter = open()
        meter.begin(1)
        meter.sample(1, 30, 100)
        meter.end(1)
        meter.begin(2, continueSession = true)
        meter.sample(1, 9999, 9999)
        meter.sample(2, 1, 9)
        clock += 1000
        meter.sample(2, 3, 17)
        assertEquals(33L, meter.stats.value.sessionUpload)
        assertEquals(117L, meter.stats.value.bootDownload)
        assertEquals(117L, meter.stats.value.sessionDownload)
        assertEquals(8L, meter.stats.value.downloadBytesPerSecond)
    }

    @Test fun totalsRemainMonotonicBeyondInspectorHistoryLimit() {
        val meter = open()
        meter.begin(1)
        for (flow in 1L..640L) {
            clock += 30
            meter.sample(1, 40 * flow, 2000 * flow)
        }
        val current = meter.stats.value
        assertEquals(1_280_000L, current.sessionDownload)
        assertEquals(current.sessionUpload, current.bootUpload)
    }
}
