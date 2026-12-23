package io.github.gittezla.lorecue.core

import kotlin.math.abs

/**
 * Records what was heard: the position in the book and the listening session for the statistics.
 *
 * The player is the only source of the position. The recorder writes it to the phone on every tick, whether or
 * not the server can be reached or a sync is running. It knows neither the network nor the server.
 */
class Recorder(
    private val store: ProgressStore,
    private val wall: () -> Long,
    /** A clock that never jumps, for the time spent listening. */
    private val mono: () -> Long,
    private val newId: () -> String,
    /** Calendar day of a moment ("2026-12-07") in the phone's time zone. */
    private val day: (Long) -> String = { Days.of(it) },
) {
    private var session: ListenSession? = null
    private var playingSince = 0L
    private var lastPauseNote: Pair<String, Double>? = null

    /** The book that has been playing since the last recorded pause. Without it the player's position is nothing new. */
    private var heardItem: String? = null

    /** Listening time per day that is not in the database yet (a write failed). */
    private val unsaved = LinkedHashMap<String, Double>()

    /** The session as it last went into the database. */
    private var savedSession: ListenSession? = null

    /** Playback starts or resumes. */
    @Synchronized
    fun onPlay(itemId: String, time: Double) {
        heardItem = itemId
        val now = wall()
        val current = session
        // A session belongs to exactly one day, the one it began on: that way phone and server count alike
        if (current == null || current.itemId != itemId || now - current.updatedAt > SESSION_GAP_MS || !sameDay(current, now)) {
            current?.let { store.saveSession(it.copy(closed = true)) }
            session = ListenSession(newId(), itemId, startedAt = now, updatedAt = now, listened = 0.0, startTime = time, time = time)
        }
        playingSince = mono()
    }

    /** Called regularly during playback with the player's position. */
    @Synchronized
    fun onTick(itemId: String, time: Double, duration: Double) {
        heardItem = itemId
        save(itemId, time, duration, stillPlaying = true)
    }

    /**
     * Playback stops (pause, end, error, service shut down). If the book did not play since the last time, nothing
     * happens: a sync may have taken over another position by now, and the player's would be outdated. If writing
     * fails, another call makes up for it.
     */
    @Synchronized
    fun onPause(itemId: String, time: Double, duration: Double) {
        if (heardItem != itemId) return
        save(itemId, time, duration, stillPlaying = false)
        if (lastPauseNote?.let { it.first == itemId && abs(it.second - time) < 1.0 } != true) {
            store.addHistory(itemId, wall(), time, null, Note.PAUSED)
            lastPauseNote = itemId to time
        }
        heardItem = null
    }

    /** Moved by hand: seeking, a chapter, or a position from the history. */
    @Synchronized
    fun onSeek(itemId: String, from: Double, to: Double, duration: Double, note: Note = Note.SEEK) {
        val now = wall()
        if (abs(to - from) >= JUMP_NOTE_S) store.addHistory(itemId, now, to, from, note)
        // A session from yesterday or from before a long pause stays as it is, the server would count it for today otherwise
        val s = session?.takeIf { it.itemId == itemId && now - it.updatedAt <= SESSION_GAP_MS && sameDay(it, now) }?.copy(time = to, updatedAt = now)
        if (s != null) session = s
        val before = heardItem
        // If writing fails, the next pause makes up for it
        heardItem = itemId
        store.record(itemId, to, duration, now, s)
        heardItem = before
        if (s != null) savedSession = s
    }

    /** Ends the session (another book, player closed). */
    @Synchronized
    fun close() {
        val open = session
        session = null
        playingSince = 0
        open?.let { store.saveSession(it.copy(closed = true)) }
    }

    private fun save(itemId: String, time: Double, duration: Double, stillPlaying: Boolean) {
        val now = wall()
        var s = session?.takeIf { it.itemId == itemId }
        if (playingSince > 0 && s != null) {
            val added = ((mono() - playingSince) / 1000.0).coerceIn(0.0, MAX_STEP_S)
            s = s.copy(listened = s.listened + added, updatedAt = withinDay(s, now), time = time)
            session = s
            if (added > 0.0) day(s.startedAt).let { unsaved[it] = (unsaved[it] ?: 0.0) + added }
        }
        playingSince = if (stillPlaying) mono() else 0
        // Everything below writes. If it fails, position and listening time are due again on the next tick
        while (unsaved.isNotEmpty()) {
            val (d, seconds) = unsaved.entries.first()
            store.addHeard(d, seconds)
            unsaved.remove(d)
        }
        if (s != null && stillPlaying && !sameDay(s, now)) {
            // Midnight during playback: close the session, the new day gets its own
            store.saveSession(s.copy(closed = true))
            s = ListenSession(newId(), itemId, startedAt = now, updatedAt = now, listened = 0.0, startTime = time, time = time)
            session = s
        }
        val stored = store.progress(itemId)
        val moved = stored == null || abs(stored.time - time) >= 0.05
        if (moved) store.record(itemId, time, duration, now, s) else if (s != null && s.listened > 0 && s != savedSession) store.saveSession(s)
        savedSession = s
    }

    private fun sameDay(s: ListenSession, at: Long) = day(at) == day(s.startedAt)

    /**
     * [now], but at most the last moment of the day the session began on. The server files a reported session under
     * the day of its `updatedAt`, so it would move to the new day as a whole otherwise.
     */
    private fun withinDay(s: ListenSession, now: Long): Long {
        if (sameDay(s, now)) return now
        var inside = maxOf(s.updatedAt, s.startedAt)
        var after = now
        while (after - inside > 1) {
            val middle = inside + (after - inside) / 2
            if (sameDay(s, middle)) inside = middle else after = middle
        }
        return inside
    }

    companion object {
        /** After a pause this long a new session begins. */
        const val SESSION_GAP_MS = 20 * 60_000L

        /** A single tick never counts more than this as heard, in case the device was asleep. */
        const val MAX_STEP_S = 30.0

        /** Jumps of at least this length go into the history. */
        const val JUMP_NOTE_S = 60.0
    }
}
