package dev.surgebridge.app.runtime

import dev.surgebridge.core.Profile
import dev.surgebridge.core.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProxyProbeSessionTest {
    private val profile = Profile(
        general = mapOf("proxy-test-url" to "https://fallback.test/status", "test-timeout" to "3"),
        proxies = (1..6).map { number ->
            val options = if (number == 1) mapOf("test-url" to "https://custom.test:8443/check?token=secret", "test-timeout" to "0.5") else emptyMap()
            Proxy("p$number", "ss", "proxy.test", 443, options)
        }
    )

    @Test fun dashboardGracePeriodDoesNotBlockGroupOrManualTests() = runBlocking {
        val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val tests = ProxyProbeSession(profile, CoroutineScope(Dispatchers.IO), MutableStateFlow(true),
            { name, _, _ -> calls.add(name); 10L }, {})
        try {
            tests.start(dashboardDelayMs = 60_000)
            tests.retest("p1")
            withTimeout(2_000) {
                tests.test("p2", 0).await()
                while ("p1" !in calls) delay(5)
            }
            assertEquals(setOf("p1", "p2"), calls)
        } finally { tests.close() }
    }

    @Test fun equivalentTestsShareTheBoundedProbeAndNodeSettings() = runBlocking {
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val calls = AtomicInteger()
        val entered = CountDownLatch(3)
        val release = CountDownLatch(1)
        val tests = ProxyProbeSession(profile, CoroutineScope(Dispatchers.IO), MutableStateFlow(false), { name, url, timeout ->
            val count = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, count) }
            calls.incrementAndGet()
            try {
                if (name == "p1") {
                    assertEquals("https://custom.test:8443/check?token=secret", url)
                    assertEquals(500L, timeout)
                } else {
                    assertEquals("https://fallback.test/status", url)
                    assertEquals(3000L, timeout)
                }
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                11L
            } finally { active.decrementAndGet() }
        }, {})
        try {
            val first = tests.test("p1", 0)
            val batch = profile.proxies.map { tests.test(it.name, 60_000) }
            assertSame(first, batch.first())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(3, maximum.get())
            release.countDown()
            assertEquals("https://custom.test:8443", batch.awaitAll().first().endpoint)
            assertEquals(6, calls.get())
            assertEquals(3, maximum.get())
            assertEquals(ProbeStatus.REACHABLE, tests.test("p1", 60_000).await().status)
            assertEquals(6, calls.get())
        } finally { release.countDown(); tests.close() }
    }

    @Test fun closingDashboardStopsSchedulingAndReopeningChecksOnlyStaleNodes() = runBlocking {
        val visible = MutableStateFlow(false)
        val snapshot = AtomicReference<Map<String, ProxyHealth>>()
        val release = CountDownLatch(1)
        val firstBatch = CountDownLatch(3)
        val calls = AtomicInteger()
        val tests = ProxyProbeSession(profile, CoroutineScope(Dispatchers.IO), visible, { _, _, _ ->
            calls.incrementAndGet()
            firstBatch.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            1L
        }, snapshot::set)
        try {
            tests.start()
            assertTrue(snapshot.get().values.all { it.status == ProbeStatus.UNTESTED })
            tests.retest("p1")
            visible.value = true
            assertTrue(firstBatch.await(5, TimeUnit.SECONDS))
            visible.value = false
            release.countDown()
            withTimeout(5_000) {
                while (snapshot.get().values.count { it.status == ProbeStatus.REACHABLE } != 3) delay(5)
            }
            assertEquals(3, calls.get())
            visible.value = true
            withTimeout(5_000) {
                while (snapshot.get().values.any { it.status != ProbeStatus.REACHABLE }) delay(5)
            }
            assertEquals(6, calls.get())
        } finally { release.countDown(); tests.close() }
    }

    @Test fun networkChangeDiscardsLateCompletionAndOldFailures() = runBlocking {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val snapshot = AtomicReference<Map<String, ProxyHealth>>()
        val tests = ProxyProbeSession(profile, CoroutineScope(Dispatchers.IO), MutableStateFlow(false), { _, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    200L
                }
                2 -> error("dial: context deadline exceeded with private information")
                else -> error("proxy authentication failed secret")
            }
        }, snapshot::set)
        try {
            val first = tests.test("p1", 0)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            tests.invalidate()
            val timeout = tests.test("p1", 60_000).await()
            assertEquals(ProbeStatus.TIMED_OUT, timeout.status)
            release.countDown()
            first.await()
            assertEquals(timeout, snapshot.get().getValue("p1"))
            tests.invalidate()
            assertTrue(snapshot.get().getValue("p1").stale)
            val failed = tests.test("p1", 60_000).await()
            assertEquals(ProbeStatus.FAILED, failed.status)
            assertFalse(failed.stale)
            assertEquals("代理认证失败", failed.reason)
        } finally { release.countDown(); tests.close() }
    }
}
