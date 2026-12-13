package dev.surgebridge.app.runtime

import dev.surgebridge.app.runtime.CoreController.ConnectionRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One event batch is published atomically; a late callback from a retired engine is ignored. */
internal class TrafficHistory(private val finishedLimit: Int = 500) {
    sealed interface Change {
        data class Record(val value: ConnectionRecord) : Change
        data class Delta(val id: String, val upload: Long, val download: Long, val closedAt: Long?) : Change
    }

    private val byId = linkedMapOf<String, ConnectionRecord>()
    private val finished = java.util.TreeSet(compareBy<ConnectionRecord> { it.closedAt ?: it.createdAt }.thenBy { it.id })
    private var generation = 0L
    private val mutable = MutableStateFlow<List<ConnectionRecord>>(emptyList())
    val records = mutable.asStateFlow()

    @Synchronized fun begin(continueSession: Boolean = false): Long {
        if (!continueSession) {
            byId.clear()
            finished.clear()
            mutable.value = emptyList()
        }
        return ++generation
    }

    @Synchronized fun apply(session: Long, changes: List<Change>, reset: Boolean, now: Long = System.currentTimeMillis()) {
        if (session != generation || (!reset && changes.isEmpty())) return
        if (reset) {
            val snapshotIds = changes.filterIsInstance<Change.Record>().mapTo(hashSetOf()) { it.value.id }
            closeMissing(snapshotIds, now)
        }
        for (change in changes) when (change) {
            is Change.Record -> put(change.value)
            is Change.Delta -> byId[change.id]?.let { previous ->
                put(previous.copy(upload = previous.upload + change.upload,
                    download = previous.download + change.download, closed = previous.closed || change.closedAt != null,
                    closedAt = change.closedAt ?: previous.closedAt))
            }
        }
        publish()
    }

    @Synchronized fun end(session: Long, now: Long = System.currentTimeMillis()) {
        if (session != generation) return
        generation++
        closeMissing(emptySet(), now)
        publish()
    }

    private fun put(record: ConnectionRecord) {
        val previous = byId.put(record.id, record)
        if (previous?.closed == true) finished.remove(previous)
        if (record.closed) finished.add(record)
    }

    private fun closeMissing(live: Set<String>, now: Long) {
        for (entry in byId.entries) {
            val record = entry.value
            if (!record.closed && entry.key !in live) {
                val closed = record.copy(closed = true, closedAt = now)
                entry.setValue(closed)
                finished.add(closed)
            }
        }
    }

    private fun publish() {
        while (finished.size > finishedLimit) byId.remove(finished.pollFirst()!!.id)
        mutable.value = byId.values.toList()
    }
}
