package dev.surgebridge.app.runtime

import dev.surgebridge.app.runtime.CoreController.ConnectionRecord
import dev.surgebridge.app.runtime.TrafficHistory.Change
import org.junit.Assert.*
import org.junit.Test

class TrafficHistoryTest {
    private fun record(id: String, closedAt: Long? = null) = Change.Record(ConnectionRecord(
        id, emptyList(), "[2001:db8::1]:443", "", "tcp", "FINAL", "DIRECT", listOf("DIRECT"),
        0, 0, closedAt != null, createdAt = 1, closedAt = closedAt
    ))

    @Test fun retentionKeepsActiveAndLatestFinishedRegardlessOfSnapshotOrder() {
        val history = TrafficHistory(finishedLimit = 2)
        val session = history.begin()
        history.apply(session, listOf(record("live"), record("third", 30), record("first", 10), record("second", 20)), true)
        assertEquals(setOf("live", "second", "third"), history.records.value.map { it.id }.toSet())
        val live = history.records.value.first { it.id == "live" }
        assertEquals("2001:db8::1", live.host)
        assertEquals(443, live.port)
        history.apply(session, listOf(Change.Delta("live", 5, 7, 40)), false)
        assertEquals(setOf("third", "live"), history.records.value.map { it.id }.toSet())
        assertEquals(7, history.records.value.first { it.id == "live" }.download)
    }

    @Test fun hotReloadKeepsTheOldConnectionDecisionBesideTheNewOne() {
        val history = TrafficHistory()
        val before = history.begin()
        history.apply(before, listOf(record("previous")), false)
        history.end(before, 200)
        val after = history.begin(continueSession = true)
        history.apply(after, listOf(record("next")), true)
        assertEquals(200L, history.records.value.first { it.id == "previous" }.closedAt)
        assertFalse(history.records.value.first { it.id == "next" }.closed)
    }

    @Test fun disconnectKeepsRowsAndLateCallbacksCannotMixSessions() {
        val history = TrafficHistory()
        val first = history.begin()
        history.apply(first, listOf(record("active")), false)
        history.end(first, 100)
        assertEquals(100L, history.records.value.single().closedAt)
        history.apply(first, listOf(record("late")), false)
        assertEquals("active", history.records.value.single().id)
        val second = history.begin()
        assertTrue(history.records.value.isEmpty())
        history.apply(first, listOf(record("old")), true)
        history.apply(second, listOf(record("new")), true)
        assertEquals("new", history.records.value.single().id)
    }
}
