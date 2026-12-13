package dev.surgebridge.app.runtime

import dev.surgebridge.core.Profile
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

enum class ProbeStatus { UNTESTED, TESTING, REACHABLE, TIMED_OUT, FAILED }

data class ProxyHealth(
    val endpoint: String,
    val status: ProbeStatus = ProbeStatus.UNTESTED,
    val latencyMs: Long? = null,
    val checkedAt: Long? = null,
    val reason: String? = null,
    val stale: Boolean = false
)

private const val FRESH_MS = 60_000L
private const val PARALLELISM = 3
private const val DEFAULT_URL = "https://www.gstatic.com/generate_204"

/** Holds immutable probe settings and one shared set of in-flight tests per VPN session. */
internal class ProxyProbeSession(
    private val profile: Profile,
    parent: CoroutineScope,
    private val visible: StateFlow<Boolean>,
    private val probe: (String, String, Long) -> Long,
    private val publish: (Map<String, ProxyHealth>) -> Unit,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallMs: () -> Long = System::currentTimeMillis
) {
    private data class Settings(val url: String, val timeoutMs: Long)
    private data class Sample(val result: ProxyHealth, val elapsed: Long)

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val permits = Semaphore(PARALLELISM)
    private val physical = profile.proxies.associateBy { it.name }
    private val settings = (physical.keys + profile.groups.flatMap { it.members }).associateWith { name ->
        val options = physical[name]?.options.orEmpty()
        val testKey = if (name == "DIRECT") "internet-test-url" else "proxy-test-url"
        val url = options["test-url"] ?: profile.general[testKey] ?: DEFAULT_URL
        val seconds = (options["test-timeout"] ?: profile.general["test-timeout"])?.toDoubleOrNull() ?: 5.0
        Settings(url, (seconds * 1000).toLong().coerceIn(1L, FRESH_MS))
    }
    private val pending = mutableMapOf<String, Deferred<ProxyHealth>>()
    private val last = mutableMapOf<String, Sample>()
    private val network = MutableStateFlow(0L)
    private var dashboard = physical.keys.associateWith { ProxyHealth(endpoint(settings.getValue(it).url)) }

    fun start(dashboardDelayMs: Long = 0) {
        synchronized(this) { publish(dashboard) }
        scope.launch {
            // Only the background sweep waits. Group selection and user retests remain immediate.
            delay(dashboardDelayMs)
            combine(visible, network) { shown, generation -> shown to generation }.collectLatest { (shown, _) ->
                if (shown) while (currentCoroutineContext().isActive) {
                    sweep(FRESH_MS)
                    val wait = synchronized(this@ProxyProbeSession) {
                        physical.keys.minOfOrNull { (last[it]?.elapsed ?: 0) + FRESH_MS - elapsedMs() } ?: FRESH_MS
                    }
                    delay(wait.coerceIn(1_000L, FRESH_MS))
                }
            }
        }
    }

    fun retest(name: String?) {
        if (!visible.value || !scope.isActive) return
        if (name == null) scope.launch { sweep(0) }
        else if (name in physical) test(name, 0)
    }

    private suspend fun sweep(maxAgeMs: Long) = coroutineScope {
        val remaining = physical.keys.iterator()
        repeat(minOf(physical.size, PARALLELISM)) {
            launch {
                while (isActive && visible.value) {
                    val name = synchronized(remaining) { if (remaining.hasNext()) remaining.next() else null } ?: break
                    test(name, maxAgeMs).await()
                }
            }
        }
    }

    @Synchronized
    fun invalidate() {
        network.value++
        pending.clear()
        last.clear()
        dashboard = dashboard.mapValues { (_, previous) ->
            if (previous.checkedAt == null) ProxyHealth(previous.endpoint)
            else previous.copy(status = if (previous.status == ProbeStatus.TESTING) ProbeStatus.UNTESTED else previous.status, stale = true)
        }
        publish(dashboard)
    }

    @Synchronized
    fun close() {
        scope.cancel()
        pending.clear()
    }

    /** Concurrent consumers share even a forced test. Freshness is measured by a monotonic clock. */
    @Synchronized
    fun test(name: String, maxAgeMs: Long): Deferred<ProxyHealth> {
        pending[name]?.let { return it }
        last[name]?.let { if (elapsedMs() - it.elapsed < maxAgeMs) return CompletableDeferred(it.result) }
        val generation = network.value
        val spec = settings.getValue(name)
        val destination = endpoint(spec.url)
        dashboard[name]?.let { update(name, it.copy(status = ProbeStatus.TESTING, reason = null)) }
        val job = scope.async(start = CoroutineStart.LAZY) {
            permits.withPermit {
                currentCoroutineContext().ensureActive()
                if (network.value != generation) return@withPermit ProxyHealth(destination, stale = true)
                val result = try {
                    val latency = probe(name, spec.url, spec.timeoutMs)
                    ProxyHealth(destination, ProbeStatus.REACHABLE, latencyMs = latency, checkedAt = wallMs())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure(destination, e.message.orEmpty(), wallMs())
                }
                synchronized(this@ProxyProbeSession) {
                    if (scope.isActive && network.value == generation) {
                        pending.remove(name)
                        last[name] = Sample(result, elapsedMs())
                        if (name in physical) update(name, result)
                    }
                }
                result
            }
        }
        pending[name] = job
        job.start()
        return job
    }

    private fun update(name: String, result: ProxyHealth) {
        dashboard = dashboard + (name to result)
        publish(dashboard)
    }

    companion object {
        // Paths, query strings and userinfo may contain credentials. Only publish the probe's origin.
        internal fun endpoint(url: String): String = runCatching {
            val uri = URI(url)
            val host = requireNotNull(uri.host)
            URI(uri.scheme, null, host, uri.port, null, null, null).toASCIIString()
        }.getOrDefault("—")

        private fun failure(endpoint: String, message: String, checkedAt: Long): ProxyHealth {
            val text = message.lowercase()
            val timedOut = text.contains("timeout") || text.contains("timed out") || text.contains("deadline exceeded")
            val reason = when {
                timedOut -> "请求超时"
                "authenticat" in text || "unauthorized" in text -> "代理认证失败"
                "certificate" in text || "x509" in text -> "证书验证失败"
                "no such host" in text || "server misbehaving" in text -> "域名解析失败"
                "connection refused" in text -> "连接被拒绝"
                "reset by peer" in text || "eof" in text -> "对端关闭了连接"
                "unreachable" in text || "no route to host" in text -> "网络不可达"
                else -> "探测请求失败"
            }
            return ProxyHealth(endpoint, if (timedOut) ProbeStatus.TIMED_OUT else ProbeStatus.FAILED, checkedAt = checkedAt, reason = reason)
        }
    }
}
