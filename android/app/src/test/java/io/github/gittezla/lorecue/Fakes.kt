package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.Conflict
import io.github.gittezla.lorecue.core.Days
import io.github.gittezla.lorecue.core.HistoryEntry
import io.github.gittezla.lorecue.core.ListenSession
import io.github.gittezla.lorecue.core.LocalProgress
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ProgressState
import io.github.gittezla.lorecue.core.ProgressStore
import io.github.gittezla.lorecue.core.ServerApi
import io.github.gittezla.lorecue.core.ServerProgress
import java.io.IOException

/** Storage in memory that behaves like the database on the phone. */
class MemoryStore : ProgressStore {
    val rows = LinkedHashMap<String, LocalProgress>()
    val sessionRows = LinkedHashMap<String, ListenSession>()
    val history = ArrayList<HistoryEntry>()
    val heard = HashMap<String, Double>()

    override fun addHeard(day: String, seconds: Double) {
        heard[day] = (heard[day] ?: 0.0) + seconds
    }

    override fun progress(itemId: String) = rows[itemId]
    override fun allProgress() = rows.values.toList()

    /** The next write fails, as it does when the storage is full. */
    var failNext = false

    /** Every write of a position, a session or the history fails. */
    var full = false

    private fun room() {
        if (full) throw IllegalStateException("storage full")
    }

    override fun record(itemId: String, time: Double, duration: Double, at: Long, session: ListenSession?) {
        if (failNext) {
            failNext = false
            throw IllegalStateException("storage full")
        }
        room()
        val old = rows[itemId] ?: LocalProgress(itemId)
        val length = if (duration > 0) duration else old.duration
        rows[itemId] = old.copy(
            time = time,
            duration = length,
            finished = old.finished && length - time <= ProgressState.END_S,
            updatedAt = at,
            dirty = true,
            version = old.version + 1,
        )
        session?.let { saveSession(it) }
    }

    override fun saveSession(session: ListenSession) {
        room()
        val sent = sessionRows[session.id]?.sentUpdatedAt ?: 0
        sessionRows[session.id] = session.copy(sentUpdatedAt = sent)
    }

    override fun sessions(itemId: String) = sessionRows.values.filter { it.itemId == itemId }

    override fun itemsWithUnsentSessions() =
        sessionRows.values.filter { it.listened >= 1.0 && it.updatedAt > it.sentUpdatedAt }.map { it.itemId }.toSet()

    override fun markSessionSent(id: String, sentUpdatedAt: Long) {
        sessionRows[id]?.let { sessionRows[id] = it.copy(sentUpdatedAt = sentUpdatedAt) }
    }

    override fun dropSession(id: String) {
        sessionRows.remove(id)
    }

    override fun cleanSessions(olderThan: Long) {
        sessionRows.values.removeAll { s ->
            val done = s.sentUpdatedAt >= s.updatedAt || s.listened < 1.0
            done && (s.closed || s.updatedAt < olderThan) && rows[s.itemId]?.dirty != true
        }
    }

    override fun commitSynced(itemId: String, expectVersion: Long, server: ServerProgress): Boolean {
        if (itemId !in rows && expectVersion > 0) return false
        val old = rows[itemId] ?: LocalProgress(itemId)
        val clean = old.version == expectVersion
        rows[itemId] = old.copy(
            baseTime = server.time,
            baseLastUpdate = server.lastUpdate,
            dirty = if (clean) false else old.dirty,
            finished = if (clean) server.finished else old.finished,
            duration = if (old.duration > 0) old.duration else server.duration,
        )
        questions.remove(itemId)
        clearSent(itemId)
        return clean
    }

    override fun adoptServer(itemId: String, expectVersion: Long, server: ServerProgress, noteAt: Long?): Boolean {
        val old = rows[itemId] ?: LocalProgress(itemId)
        if (old.version != expectVersion || old.dirty) return false
        if (noteAt != null) addHistory(itemId, noteAt, server.time, old.time, Note.FROM_SERVER)
        rows[itemId] = old.copy(
            time = server.time,
            duration = if (server.duration > 0) server.duration else old.duration,
            updatedAt = server.lastUpdate,
            baseTime = server.time,
            baseLastUpdate = server.lastUpdate,
            finished = server.finished,
        )
        questions.remove(itemId)
        clearSent(itemId)
        return true
    }

    private val questions = LinkedHashMap<String, Conflict>()
    private val sent = HashMap<String, Set<Double>>()

    override fun conflict(itemId: String) = questions[itemId]
    override fun conflicts() = questions.values.toList()
    override fun saveConflict(conflict: Conflict) {
        questions[conflict.itemId] = conflict
    }

    override fun dropConflict(itemId: String) {
        questions.remove(itemId)
    }

    override fun settle(itemId: String, server: ServerProgress) {
        rows[itemId]?.let { rows[itemId] = it.copy(baseTime = server.time, baseLastUpdate = server.lastUpdate) }
        questions.remove(itemId)
    }

    override fun sent(itemId: String) = sent[itemId].orEmpty().toList()
    override fun addSent(itemId: String, time: Double) {
        sent[itemId] = sent[itemId].orEmpty() + time
    }

    override fun clearSent(itemId: String) {
        sent.remove(itemId)
    }

    override fun addHistory(itemId: String, at: Long, time: Double, fromTime: Double?, note: Note) {
        room()
        history += HistoryEntry(history.size + 1L, itemId, at, time, fromTime, note)
    }
}

/**
 * Audiobookshelf as far as syncing touches it. It behaves like version 2.38 when a session is reported or a
 * position is written.
 */
class FakeAbs(private val wall: () -> Long) : ServerApi {
    val progress = HashMap<String, ServerProgress>()
    val sessions = LinkedHashMap<String, ListenSession>()
    val knownItems = HashSet<String>()
    val durations = HashMap<String, Double>()

    /** The server cannot be reached. */
    var offline = false

    /** The connection breaks after this many more calls, -1 for never. */
    var dropAfterCalls = -1

    /** The answer with all positions is empty, although the server still has them. */
    var emptyList = false

    /** The server stores a wrong position, to check that writes are read back. */
    var corruptWrites = false

    /** Runs once after the next session has arrived. */
    var afterSession: (() -> Unit)? = null
    var calls = 0
    val writes = ArrayList<String>()

    private fun call() {
        if (offline) throw IOException("unreachable")
        if (dropAfterCalls == 0) {
            offline = true
            dropAfterCalls = -1
            throw IOException("connection lost")
        }
        if (dropAfterCalls > 0) dropAfterCalls--
        calls++
    }

    override fun allProgress(): Map<String, ServerProgress> {
        call()
        return if (emptyList) emptyMap() else HashMap(progress)
    }

    override fun getProgress(itemId: String): ServerProgress? {
        call()
        return progress[itemId]
    }

    override fun patchProgress(itemId: String, time: Double, duration: Double, lastUpdate: Long) {
        call()
        if (itemId !in knownItems) throw ApiException(404, "Library item not found")
        apply(itemId, if (corruptWrites) time + 30 else time, duration, lastUpdate)
        writes += "patch $itemId $time"
    }

    override fun hasItem(itemId: String): Boolean {
        call()
        return itemId in knownItems
    }

    /** Listening time per day as the server counts it. The day comes from the start of a session when it is first sent, later from its last change. */
    fun daysHeard(): Map<String, Double> = sessions.values.groupBy { dayOf.getValue(it.id) }.mapValues { (_, s) -> s.sumOf { it.listened } }
    private val dayOf = HashMap<String, String>()

    override fun postSession(session: ListenSession): Boolean {
        call()
        if (session.itemId !in knownItems) return false
        dayOf[session.id] = Days.of(if (session.id in sessions) session.updatedAt else session.startedAt, java.time.ZoneOffset.UTC)
        sessions[session.id] = session
        val current = progress[session.itemId]
        // The server only takes the position of a session if its own is not newer
        if (current == null || current.lastUpdate <= session.updatedAt) {
            apply(session.itemId, session.time, durations[session.itemId] ?: 0.0, session.updatedAt)
            writes += "session ${session.itemId} ${session.time}"
        }
        afterSession?.also { afterSession = null }?.invoke()
        return true
    }

    /** Another device writes, for example the web player. */
    fun otherWriter(itemId: String, time: Double, at: Long = wall()) {
        apply(itemId, time, durations[itemId] ?: 0.0, at)
    }

    private fun apply(itemId: String, time: Double, duration: Double, lastUpdate: Long) {
        val d = if (duration > 0) duration else (durations[itemId] ?: 0.0)
        val finished = d > 0 && d - time < 10
        progress[itemId] = ServerProgress(time, d, lastUpdate, finished)
    }
}

/** A clock that tests can set. */
class TestClock(var now: Long = 1_796_650_000_000L) {
    fun advance(seconds: Double) {
        now += (seconds * 1000).toLong()
    }
}
