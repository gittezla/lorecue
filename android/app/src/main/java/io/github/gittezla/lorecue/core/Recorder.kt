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

    /**
     * The book whose position could not be written last time because the storage is full. Until that is made up for only
     * the player knows the right one. The stored one is old and must not move the player back.
     */
    @Volatile
    var unwritten: String? = null
        private set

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

    /**
     * Moved by hand: seeking, a chapter, or a position from the history. If writing fails, the next pause makes up for
     * it. A book that is not in the player ([loaded] is false) has no next pause, so everything stays as it was.
     */
    @Synchronized
    fun onSeek(itemId: String, from: Double, to: Double, duration: Double, note: Note = Note.SEEK, loaded: Boolean = true) {
        val now = wall()
        // A session from yesterday or from before a long pause stays as it is, the server would count it for today otherwise
        val s = session?.takeIf { it.itemId == itemId && now - it.updatedAt <= SESSION_GAP_MS && sameDay(it, now) }?.let { it.copy(time = to, updatedAt = maxOf(now, it.updatedAt)) }
        val before = heardItem
        if (loaded) {
            if (s != null) session = s
            heardItem = itemId
            unwritten = itemId
        }
        // The position first and then the history. If there is only room for one of them, the position counts
        store.record(itemId, to, duration, now, s)
        if (s != null) {
            session = s
            savedSession = s
        }
        if (unwritten == itemId) unwritten = null
        heardItem = before
        if (abs(to - from) >= JUMP_NOTE_S) store.addHistory(itemId, now, to, from, note)
    }

    /** Ends the session (another book, player closed). */
    @Synchronized
    fun close() {
        val open = session
        session = null
        playingSince = 0
        // The player gives the book away. From here on the database counts again, even if the last write failed
        unwritten = null
        heardItem = null
        open?.let { store.saveSession(it.copy(closed = true)) }
    }

    /** The account has left the phone. Listening time that never reached the database is not that of the next one. */
    @Synchronized
    fun forget() {
        session = null
        savedSession = null
        playingSince = 0
        lastPauseNote = null
        heardItem = null
        unwritten = null
        unsaved.clear()
    }

    private fun save(itemId: String, time: Double, duration: Double, stillPlaying: Boolean) {
        val now = wall()
        unwritten = itemId
        var s = session?.takeIf { it.itemId == itemId }
        if (playingSince > 0 && s != null) {
            val added = ((mono() - playingSince) / 1000.0).coerceIn(0.0, MAX_STEP_S)
            s = s.copy(listened = s.listened + added, updatedAt = if (added > 0.0) later(s, now) else maxOf(withinDay(s, now), s.updatedAt), time = time)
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
        unwritten = null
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

    /**
     * Like [withinDay], but always after the last report of the session. If somebody set the clock back, what was heard
     * since would count as reported already.
     */
    private fun later(s: ListenSession, now: Long): Long {
        val at = withinDay(s, now)
        return if (at > s.updatedAt) at else if (sameDay(s, s.updatedAt + 1)) s.updatedAt + 1 else s.updatedAt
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
