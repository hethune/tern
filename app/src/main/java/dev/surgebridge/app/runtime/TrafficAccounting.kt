package dev.surgebridge.app.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToLong

data class TrafficStats(
    val running: Boolean = false,
    val hasSession: Boolean = false,
    val sessionUpload: Long = 0,
    val sessionDownload: Long = 0,
    val bootUpload: Long = 0,
    val bootDownload: Long = 0,
    val partialBoot: Boolean = true,
    val uploadBytesPerSecond: Long? = null,
    val downloadBytesPerSecond: Long? = null
)

/** The totals and the engine snapshot already included in them are written atomically. */
internal data class TrafficCheckpoint(
    val boot: Int, val partialBoot: Boolean,
    val bootUpload: Long, val bootDownload: Long,
    val hasSession: Boolean, val sessionUpload: Long, val sessionDownload: Long
)

internal interface TrafficStore {
    val boot: Int
    fun load(): TrafficCheckpoint?
    fun save(checkpoint: TrafficCheckpoint): Boolean
}

/** Only this class owns the aggregate totals. UI recreation and history eviction never reset them. */
internal class TrafficAccounting(private val elapsedMillis: () -> Long) {
    private val mutable = MutableStateFlow(TrafficStats())
    val stats = mutable.asStateFlow()
    private var store: TrafficStore? = null
    private var lastSaved: TrafficCheckpoint? = null
    private var savedAt = 0L
    private var activeSession: Long? = null
    private var sessionBaseUpload = 0L
    private var sessionBaseDownload = 0L
    private var sampledAt: Long? = null
    private var sampledUpload = 0L
    private var sampledDownload = 0L

    @Synchronized fun initialize(open: () -> TrafficStore) {
        if (store != null) return
        val storage = open()
        val saved = storage.load()
        store = storage
        lastSaved = saved
        val sameBoot = saved?.takeIf { it.boot == storage.boot }
        val knownNewBoot = storage.boot >= 0 && saved != null && saved.boot >= 0 && sameBoot == null
        mutable.value = TrafficStats(
            partialBoot = sameBoot?.partialBoot ?: !knownNewBoot,
            bootUpload = sameBoot?.bootUpload ?: 0,
            bootDownload = sameBoot?.bootDownload ?: 0,
            hasSession = saved?.hasSession == true,
            sessionUpload = saved?.sessionUpload ?: 0,
            sessionDownload = saved?.sessionDownload ?: 0
        )
        checkpoint(elapsedMillis(), force = true)
    }

    @Synchronized fun begin(session: Long, continueSession: Boolean = false) {
        check(store != null)
        activeSession = session
        sampledAt = null
        sessionBaseUpload = if (continueSession) mutable.value.sessionUpload else 0
        sessionBaseDownload = if (continueSession) mutable.value.sessionDownload else 0
        mutable.value = mutable.value.copy(running = true, hasSession = true, sessionUpload = sessionBaseUpload,
            sessionDownload = sessionBaseDownload, uploadBytesPerSecond = null, downloadBytesPerSecond = null)
        checkpoint(elapsedMillis(), force = true)
    }

    @Synchronized fun unavailable(session: Long) {
        if (activeSession != session) return
        sampledAt = null
        mutable.value = mutable.value.copy(uploadBytesPerSecond = null, downloadBytesPerSecond = null)
    }

    @Synchronized fun sample(session: Long, upload: Long, download: Long) {
        if (activeSession != session || upload < 0 || download < 0) return
        val now = elapsedMillis()
        val previous = mutable.value
        // These counters are cumulative within one engine. Ignore duplicate or older snapshots.
        val up = maxOf(previous.sessionUpload, sessionBaseUpload + upload)
        val down = maxOf(previous.sessionDownload, sessionBaseDownload + download)
        val interval = sampledAt?.let { now - it }
        val uploadRate = rate(up - sampledUpload, interval, previous.uploadBytesPerSecond)
        val downloadRate = rate(down - sampledDownload, interval, previous.downloadBytesPerSecond)
        if (interval == null || interval > 0) {
            sampledAt = now
            sampledUpload = up
            sampledDownload = down
        }
        mutable.value = previous.copy(sessionUpload = up, sessionDownload = down,
            bootUpload = previous.bootUpload + (up - previous.sessionUpload),
            bootDownload = previous.bootDownload + (down - previous.sessionDownload),
            uploadBytesPerSecond = uploadRate, downloadBytesPerSecond = downloadRate)
        checkpoint(now)
    }

    private fun rate(bytes: Long, elapsed: Long?, previous: Long?): Long? = when {
        elapsed == null -> null
        elapsed <= 0 -> previous
        else -> (bytes * (1000.0 / elapsed)).roundToLong()
    }

    @Synchronized fun end(session: Long) {
        if (activeSession != session) return
        activeSession = null
        sampledAt = null
        mutable.value = mutable.value.copy(running = false, uploadBytesPerSecond = null, downloadBytesPerSecond = null)
        checkpoint(elapsedMillis(), force = true)
    }

    private fun checkpoint(now: Long, force: Boolean = false) {
        val storage = store ?: return
        if (!force && now - savedAt < 5_000L) return
        val s = mutable.value
        val current = TrafficCheckpoint(storage.boot, s.partialBoot, s.bootUpload, s.bootDownload,
            s.hasSession, s.sessionUpload, s.sessionDownload)
        if (current != lastSaved && storage.save(current)) {
            lastSaved = current
            savedAt = now
        }
    }
}
