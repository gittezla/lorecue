package io.github.gittezla.lorecue

import java.time.ZoneOffset
import io.github.gittezla.lorecue.core.Days
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.Recorder
import io.github.gittezla.lorecue.core.SyncEngine
import io.github.gittezla.lorecue.core.SyncEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Random

/** A phone with storage, recorder and sync against a simulated server. */
class Phone(val clock: TestClock = TestClock(), val serverClock: TestClock = clock) {
    val store = MemoryStore()
    val abs = FakeAbs { serverClock.now }
    var playing: String? = null
    private var ids = 0
    val recorder = Recorder(store, { clock.now }, { clock.now }, { "s${++ids}" }) { Days.of(it, ZoneOffset.UTC) }
    var engine = SyncEngine(store, abs, { clock.now }, { it == playing })
        private set
    val log = ArrayList<SyncEvent>()

    fun book(id: String, duration: Double = 36_000.0) {
        abs.knownItems += id
        abs.durations[id] = duration
    }

    fun time(id: String) = store.progress(id)?.time ?: 0.0

    /** Listens for [seconds] without a break, with a tick every 5 seconds, then pauses. */
    fun listen(id: String, seconds: Double, duration: Double = 36_000.0, pause: Boolean = true) {
        var t = time(id)
        recorder.onPlay(id, t)
        playing = id
        var left = seconds
        while (left > 0) {
            val step = minOf(5.0, left)
            clock.advance(step)
            if (serverClock !== clock) serverClock.advance(step)
            t += step
            left -= step
            recorder.onTick(id, t, duration)
        }
        if (pause) {
            recorder.onPause(id, t, duration)
            playing = null
        }
    }

    fun wait(seconds: Double) {
        clock.advance(seconds)
        if (serverClock !== clock) serverClock.advance(seconds)
    }

    fun sync(): List<SyncEvent> = engine.syncAll().events.also { log += it }

    /** The app was closed and opened again. Only the storage is still there. */
    fun restart() {
        engine = SyncEngine(store, abs, { clock.now }, { it == playing })
    }

    /** The two answers to a question, as the notice gives them. */
    fun keepPhone(id: String) = engine.settle(id, store.conflict(id)!!.server)
    fun takeServer(id: String) {
        val server = store.conflict(id)!!.server
        recorder.onSeek(id, time(id), server.time, 36_000.0, Note.FROM_SERVER)
        engine.settle(id, server)
    }
}

class SyncEngineTest {
    private val book = "book-1"

    @Test
    fun whatWasHeardOfflineReachesTheServer() {
        val p = Phone()
        p.book(book)
        p.abs.offline = true
        p.listen(book, 1100.0)
        assertThrows(IOException::class.java) { p.sync() }
        assertTrue(p.store.progress(book)!!.dirty)

        p.abs.offline = false
        p.sync()
        assertEquals(1100.0, p.abs.progress[book]!!.time, 0.01)
        assertFalse(p.store.progress(book)!!.dirty)
        assertEquals(1100.0, p.abs.sessions.values.single().listened, 0.5)
    }

    /**
     * The server is unreachable, the listener pauses and goes on. The recorder waits for no server call, so
     * nothing is missing afterwards.
     */
    @Test
    fun pausingAndResumingWithoutAServerLosesNothing() {
        val p = Phone()
        p.book(book)
        p.abs.otherWriter(book, 8227.7)
        p.sync()
        assertEquals(8227.7, p.time(book), 0.01)

        p.abs.offline = true
        p.listen(book, 1100.0)
        assertThrows(IOException::class.java) { p.sync() }
        p.wait(3.0)
        p.listen(book, 434.0)
        assertEquals(8227.7 + 1534.0, p.time(book), 0.01)
        assertThrows(IOException::class.java) { p.sync() }

        p.abs.offline = false
        val events = p.sync()
        assertEquals(8227.7 + 1534.0, p.abs.progress[book]!!.time, 0.01)
        assertTrue(events.none { it is SyncEvent.Adopted || it is SyncEvent.Conflict })
    }

    @Test
    fun aServerPositionIsOnlyTakenOverWhileNothingPlays() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.wait(3600.0)
        p.abs.otherWriter(book, 2400.0)

        // The book is playing and the phone has nothing new yet, so nothing is touched
        p.playing = book
        val deferred = p.sync()
        assertTrue(deferred.single() is SyncEvent.Deferred)
        assertEquals(600.0, p.time(book), 0.01)

        p.playing = null
        val adopted = p.sync().single() as SyncEvent.Adopted
        assertEquals(600.0, adopted.from, 0.01)
        assertEquals(2400.0, adopted.to, 0.01)
        assertFalse(adopted.initial)
        assertEquals(2400.0, p.time(book), 0.01)
        val note = p.store.history.last()
        assertEquals(Note.FROM_SERVER, note.note)
        assertEquals(600.0, note.fromTime!!, 0.01)
    }

    @Test
    fun undoAfterTakingOverWritesTheOldPositionBack() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.otherWriter(book, 2400.0)
        val adopted = p.sync().single() as SyncEvent.Adopted

        p.recorder.onSeek(book, adopted.to, adopted.from, 36_000.0, Note.UNDO)
        p.sync()
        assertEquals(600.0, p.abs.progress[book]!!.time, 0.01)
        assertEquals(600.0, p.time(book), 0.01)
    }

    /** Heard offline up to 900 while another device moved on to 5000. */
    private fun twoPositions() = Phone().also { p ->
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.offline = true
        p.listen(book, 300.0)
        p.wait(900.0)
        p.abs.otherWriter(book, 5000.0)
        p.abs.offline = false
    }

    private fun assertUntouched(p: Phone, server: Double) {
        assertEquals(server, p.abs.progress[book]!!.time, 0.01)
        assertTrue(p.store.progress(book)!!.dirty)
    }

    @Test
    fun ifBothSidesMovedOnNothingIsWrittenAndTheUserIsAsked() {
        val p = twoPositions()
        val writes = p.abs.writes.size
        val sent = p.abs.sessions.values.single().listened

        val question = p.sync().single() as SyncEvent.Conflict
        assertEquals(900.0, question.localTime, 0.01)
        assertEquals(5000.0, question.server.time, 0.01)
        assertEquals(900.0, p.time(book), 0.01)
        assertUntouched(p, 5000.0)
        assertEquals("sessions would move the position too", sent, p.abs.sessions.values.single().listened, 0.01)
        assertEquals(writes, p.abs.writes.size)
        assertEquals(listOf(Note.PHONE_POSITION to 900.0, Note.SERVER_POSITION to 5000.0), p.store.history.takeLast(2).map { it.note to it.time })

        // Listening goes on without an answer. It is neither asked again nor written
        p.listen(book, 120.0)
        assertTrue(p.sync().isEmpty())
        assertTrue(p.engine.syncItem(book).isEmpty())
        assertUntouched(p, 5000.0)
        assertEquals(1020.0, p.time(book), 0.01)
        assertEquals(writes, p.abs.writes.size)
        assertEquals(1, p.store.history.count { it.note == Note.SERVER_POSITION })
    }

    @Test
    fun keepingThePhoneSendsItsPositionAndTheSessionsThatWaited() {
        val p = twoPositions()
        p.sync()
        p.listen(book, 60.0)
        p.keepPhone(book)
        assertTrue(p.store.progress(book)!!.dirty)
        assertTrue(p.sync().single() is SyncEvent.Pushed)
        assertEquals(960.0, p.abs.progress[book]!!.time, 0.01)
        assertEquals(960.0, p.time(book), 0.01)
        assertEquals(960.0, p.abs.sessions.values.sumOf { it.listened }, 1.0)
        assertNull(p.store.conflict(book))
        assertTrue(p.sync().isEmpty())
    }

    @Test
    fun takingTheServerMovesThePhoneThere() {
        val p = twoPositions()
        p.sync()
        p.takeServer(book)
        p.sync()
        assertEquals(5000.0, p.time(book), 0.01)
        assertEquals(5000.0, p.abs.progress[book]!!.time, 0.01)
        assertFalse(p.store.progress(book)!!.dirty)
        assertTrue(p.sync().isEmpty())
    }

    /** Playback goes on right after the answer, before the next sync. */
    @Test
    fun listeningOnAfterTheAnswerIsNoNewQuestion() {
        val p = twoPositions()
        p.sync()
        p.takeServer(book)
        p.listen(book, 200.0)
        assertTrue(p.sync().single() is SyncEvent.Pushed)
        assertEquals(5200.0, p.abs.progress[book]!!.time, 0.01)
    }

    @Test
    fun ifTheServerMovesOnAgainTheUserIsAskedAgain() {
        val p = twoPositions()
        p.sync()
        // Before the answer
        p.abs.otherWriter(book, 5600.0)
        assertEquals(5600.0, (p.sync().single() as SyncEvent.Conflict).server.time, 0.01)
        assertEquals(5600.0, p.store.conflict(book)!!.server.time, 0.01)
        // Between the answer and the next sync
        p.keepPhone(book)
        p.abs.otherWriter(book, 6200.0)
        assertEquals(6200.0, (p.sync().single() as SyncEvent.Conflict).server.time, 0.01)
        assertUntouched(p, 6200.0)
        p.keepPhone(book)
        p.sync()
        assertEquals(900.0, p.abs.progress[book]!!.time, 0.01)
    }

    @Test
    fun theQuestionSurvivesARestart() {
        val p = twoPositions()
        p.sync()
        p.restart()
        assertEquals(5000.0, p.store.conflicts().single().server.time, 0.01)
        assertTrue("asked once, the open question is on the phone", p.sync().isEmpty())
        assertUntouched(p, 5000.0)
        p.keepPhone(book)
        p.restart()
        p.sync()
        assertEquals(900.0, p.abs.progress[book]!!.time, 0.01)
    }

    /** A new phone, and somebody listens before it ever saw the server. */
    @Test
    fun withoutASharedStateTheUserIsAskedAsWell() {
        val p = Phone()
        p.book(book)
        p.abs.otherWriter(book, 9719.4)
        p.abs.offline = true
        p.listen(book, 30.0)
        p.abs.offline = false
        assertEquals(9719.4, (p.sync().single() as SyncEvent.Conflict).server.time, 0.01)
        assertUntouched(p, 9719.4)
        assertTrue(p.abs.sessions.isEmpty())
        p.takeServer(book)
        p.sync()
        assertEquals(9719.4, p.time(book), 0.01)
        assertEquals(9719.4, p.abs.progress[book]!!.time, 0.01)
    }

    /** Going back on purpose changes only one side, however far it is. */
    @Test
    fun goingBackOnPurposeIsWrittenWithoutAQuestion() {
        val p = Phone()
        p.book(book)
        p.listen(book, 6000.0)
        p.sync()
        p.recorder.onSeek(book, 6000.0, 100.0, 36_000.0)
        assertTrue(p.sync().single() is SyncEvent.Pushed)
        assertEquals(100.0, p.abs.progress[book]!!.time, 0.01)
        assertTrue(p.store.conflicts().isEmpty())
    }

    /** The server notes pages of the e-book in the same record. That does not move the audio. */
    @Test
    fun aServerThatOnlyTouchedItsRecordHasNotMovedOn() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.wait(100.0)
        p.abs.otherWriter(book, 600.0)
        p.listen(book, 300.0)
        assertTrue(p.sync().single() is SyncEvent.Pushed)
        assertEquals(900.0, p.abs.progress[book]!!.time, 0.01)
    }

    /** The other device writes after the list was fetched and before this book has its turn. */
    @Test
    fun theStateFromTheListIsNotTrustedForWriting() {
        val p = Phone()
        p.book("a")
        p.book(book)
        p.listen("a", 60.0)
        p.listen(book, 600.0)
        p.sync()
        p.listen("a", 60.0)
        p.listen(book, 300.0)
        val told = ArrayList<SyncEvent>()
        p.engine.syncAll { events ->
            if (events.any { it.itemId == "a" }) p.abs.otherWriter(book, 5000.0)
            told += events
        }
        assertTrue(told.last() is SyncEvent.Conflict)
        assertUntouched(p, 5000.0)
    }

    /** The other device writes while the sessions are on their way. */
    @Test
    fun aPositionThatArrivesBetweenSessionsAndPositionIsKept() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.listen(book, 300.0)
        p.abs.afterSession = { p.abs.otherWriter(book, 5000.0) }
        assertTrue(p.sync().single() is SyncEvent.Conflict)
        assertUntouched(p, 5000.0)
    }

    /** A wrong clock on the phone changes nothing, the remembered state is what counts. */
    @Test
    fun aWrongClockDoesNotChangeTheOutcome() {
        for (skewHours in listOf(-5, 5)) {
            val server = TestClock()
            val phone = TestClock(server.now + skewHours * 3_600_000L)
            val p = Phone(phone, server)
            p.book(book)
            p.listen(book, 600.0)
            p.sync()
            assertEquals(600.0, p.abs.progress[book]!!.time, 0.01)

            p.abs.otherWriter(book, 1500.0)
            assertTrue(p.sync().single() is SyncEvent.Adopted)
            assertEquals(1500.0, p.time(book), 0.01)

            p.abs.offline = true
            p.listen(book, 120.0)
            p.abs.offline = false
            p.sync()
            assertEquals(1620.0, p.abs.progress[book]!!.time, 0.01)
            assertFalse(p.store.progress(book)!!.dirty)
        }
    }

    @Test
    fun aConnectionLostDuringSyncIsMadeUpForWithoutAFalseConflict() {
        for (dropAfter in 0..7) {
            val p = Phone()
            p.book(book)
            p.listen(book, 600.0)
            p.sync()
            p.abs.offline = true
            p.listen(book, 300.0)
            p.abs.offline = false

            p.abs.dropAfterCalls = dropAfter
            runCatching { p.sync() }
            p.abs.offline = false
            p.abs.dropAfterCalls = -1
            val events = p.sync() + p.sync()
            assertEquals("lost after $dropAfter calls", 900.0, p.abs.progress[book]!!.time, 0.01)
            assertTrue("lost after $dropAfter calls: $events", events.none { it is SyncEvent.Conflict || it is SyncEvent.Adopted })
            assertFalse(p.store.progress(book)!!.dirty)
            assertEquals(900.0, p.time(book), 0.01)
        }
    }

    @Test
    fun aLostConfirmationIsNoConflictAfterListeningOn() {
        val p = Phone()
        p.book(book)
        p.listen(book, 1000.0)
        p.sync()
        // The next position reaches the server, only reading it back fails
        p.listen(book, 500.0)
        for (calls in 1..6) {
            val before = p.abs.writes.count { it.startsWith("patch") }
            p.abs.dropAfterCalls = calls
            runCatching { p.sync() }
            p.abs.offline = false
            p.abs.dropAfterCalls = -1
            if (p.abs.writes.count { it.startsWith("patch") } > before && p.store.progress(book)!!.dirty) break
            p.listen(book, 100.0)
        }
        assertTrue("a write without confirmation happened", p.store.progress(book)!!.dirty)
        p.log.clear()
        p.restart()
        p.listen(book, 300.0)
        p.sync()
        assertTrue("our own older position is no conflict ${p.log}", p.log.none { it is SyncEvent.Conflict })
        assertTrue(p.store.history.none { it.note == Note.SERVER_POSITION })
        assertEquals(p.time(book), p.abs.progress[book]!!.time, 0.01)

        // A foreign position is still a conflict after that
        p.abs.otherWriter(book, 9000.0)
        p.listen(book, 60.0)
        p.sync()
        assertEquals(1, p.log.count { it is SyncEvent.Conflict })
    }

    /** Wherever the connection breaks, the foreign position stays on the server and is asked about once. */
    @Test
    fun aConflictIsNotLostWithTheConnection() {
        for (dropAfter in 1..6) {
            val p = twoPositions()
            p.abs.dropAfterCalls = dropAfter
            runCatching { p.sync() }
            p.abs.offline = false
            p.abs.dropAfterCalls = -1
            p.sync()
            p.sync()
            assertEquals("lost after $dropAfter", listOf(5000.0), p.store.history.filter { it.note == Note.SERVER_POSITION }.map { it.time })
            assertUntouched(p, 5000.0)
            p.keepPhone(book)
            p.sync()
            assertEquals("lost after $dropAfter", 900.0, p.abs.progress[book]!!.time, 0.01)
        }
    }

    /** What was taken over for the first book is reported even if the connection breaks at the second. */
    @Test
    fun takingOverIsReportedBeforeTheConnectionBreaks() {
        val p = Phone()
        p.book("a")
        p.book("b")
        p.listen("a", 600.0)
        p.sync()
        p.abs.otherWriter("a", 2400.0)
        p.listen("b", 600.0)
        for (dropAfter in 1..8) {
            p.abs.dropAfterCalls = dropAfter
            val told = ArrayList<SyncEvent>()
            val broke = runCatching { p.engine.syncAll { told += it } }.isFailure
            p.abs.offline = false
            p.abs.dropAfterCalls = -1
            if (p.time("a") == 2400.0) {
                assertTrue("lost after $dropAfter", told.any { it is SyncEvent.Adopted })
                assertTrue("breaks at the second book", broke)
                return
            }
        }
        throw AssertionError("no position was taken over before the connection broke")
    }

    /** A deleted book has no position on the server either. That does not mean the position is 0. */
    @Test
    fun aDeletedBookDoesNotResetThePosition() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.progress.remove(book)
        p.abs.knownItems -= book
        assertTrue(p.sync().isEmpty())
        assertTrue(p.engine.syncItem(book).isEmpty())
        assertEquals(600.0, p.time(book), 0.01)
        assertEquals(setOf(book), p.engine.gone)
        p.abs.knownItems += book
        p.sync()
        assertTrue(p.engine.gone.isEmpty())
    }

    @Test
    fun aBookDeletedOnTheServerIsNotAFailure() {
        val p = Phone()
        p.book(book)
        p.listen(book, 1000.0)
        p.abs.knownItems -= book
        repeat(3) { assertEquals(0, p.engine.syncAll().failedItems) }
        assertEquals("the position stays", 1000.0, p.time(book), 0.01)
        assertTrue(p.store.progress(book)!!.dirty)
        // Once it is back, the position is sent
        p.abs.knownItems += book
        p.sync()
        assertEquals(1000.0, p.abs.progress[book]!!.time, 0.01)
    }

    @Test
    fun listeningOnDuringASyncStaysPending() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0, pause = false)
        val before = p.store.progress(book)!!
        // The sync has read the position, then another tick arrives
        p.abs.patchProgress(book, before.time, before.duration, before.updatedAt)
        p.clock.advance(5.0)
        p.recorder.onTick(book, 605.0, 36_000.0)
        assertFalse(p.store.commitSynced(book, before.version, p.abs.progress[book]!!))
        assertTrue(p.store.progress(book)!!.dirty)

        p.sync()
        assertEquals(605.0, p.abs.progress[book]!!.time, 0.01)
        assertFalse(p.store.progress(book)!!.dirty)
    }

    @Test
    fun nothingCountsAsSyncedWithoutConfirmation() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.abs.corruptWrites = true
        assertEquals(1, p.engine.syncAll().failedItems)
        assertTrue(p.store.progress(book)!!.dirty)
        assertEquals(600.0, p.time(book), 0.01)

        // Whoever put that other position there, it is not replaced without asking
        p.abs.corruptWrites = false
        assertTrue(p.sync().single() is SyncEvent.Conflict)
        p.keepPhone(book)
        p.sync()
        assertEquals(600.0, p.abs.progress[book]!!.time, 0.01)
        assertFalse(p.store.progress(book)!!.dirty)
    }

    @Test
    fun theFirstSyncTakesOverQuietlyAndWithoutHistory() {
        val p = Phone()
        p.book(book)
        p.abs.otherWriter(book, 9719.4)
        val adopted = p.sync().single() as SyncEvent.Adopted
        assertTrue(adopted.initial)
        assertEquals(9719.4, p.time(book), 0.01)
        assertTrue(p.store.history.isEmpty())
        assertTrue(p.sync().isEmpty())
    }

    @Test
    fun listenedToTheEndCountsAsFinished() {
        val p = Phone()
        p.book(book, duration = 300.0)
        p.listen(book, 298.0, duration = 300.0)
        p.sync()
        assertTrue(p.abs.progress[book]!!.finished)
        assertTrue(p.store.progress(book)!!.finished)
    }

    @Test
    fun oneBrokenBookDoesNotStopTheOthers() {
        val p = Phone()
        p.book(book)
        p.listen("deleted", 60.0)
        p.listen(book, 120.0)
        val report = p.engine.syncAll()
        // A book deleted on the server is no failure that another try would fix
        assertEquals(0, report.failedItems)
        assertEquals(120.0, p.abs.progress[book]!!.time, 0.01)
        assertNull(p.abs.progress["deleted"])
        // The session of the deleted book is gone, the position stays on the phone
        assertTrue(p.store.sessions("deleted").isEmpty())
        assertEquals(60.0, p.time("deleted"), 0.01)
    }

    @Test
    fun sentSessionsDoNotMoveThePosition() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        // Seeking while paused gives a new position without new listening time
        p.wait(60.0)
        p.recorder.onSeek(book, 600.0, 200.0, 36_000.0)
        p.sync()
        assertEquals(200.0, p.abs.progress[book]!!.time, 0.01)
        assertEquals(200.0, p.time(book), 0.01)
        assertTrue(p.sync().isEmpty())
    }

    @Test
    fun ifTheServerDropsItsPositionThePhoneFollowsWhilePaused() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.progress.remove(book)
        val adopted = p.sync().single() as SyncEvent.Adopted
        assertEquals(0.0, adopted.to, 0.01)
        assertEquals(0.0, p.time(book), 0.01)
        assertTrue(p.sync().isEmpty())
    }

    /**
     * Random sequences of listening, seeking, writes from elsewhere, network loss and syncing. Checked after every step
     * 1. The position on the phone only changes by listening and seeking or by taking over the server's, and that only
     *    while paused, without a pending change and with a notice.
     * 2. What was heard on the phone is never lost.
     * 3. A position somebody else wrote stays on the server until the phone took it over or the user decided.
     * 4. In the end, with a network and an answer, the server holds exactly the position of the phone.
     */
    @Test
    fun randomRunsWithoutUnnoticedJumps() {
        for (seed in 1..300) {
            val rnd = Random(seed.toLong())
            val p = Phone()
            p.book(book)
            var expected = 0.0
            var foreign: Double? = null
            repeat(40) { step ->
                when (rnd.nextInt(9)) {
                    0, 1 -> {
                        val seconds = 5.0 * (1 + rnd.nextInt(60))
                        p.listen(book, seconds)
                        expected += seconds
                    }
                    2 -> {
                        val to = rnd.nextInt(20_000).toDouble()
                        p.recorder.onSeek(book, p.time(book), to, 36_000.0)
                        expected = to
                    }
                    3 -> foreign = rnd.nextInt(20_000).toDouble().also { p.abs.otherWriter(book, it) }
                    6 -> p.store.conflict(book)?.let {
                        // The answer counts for what was shown. A newer position is still somebody else's
                        if (it.server.time == foreign) foreign = null
                        if (rnd.nextBoolean()) p.keepPhone(book) else {
                            p.takeServer(book)
                            expected = it.server.time
                        }
                    }
                    4 -> p.abs.offline = !p.abs.offline
                    5 -> p.abs.dropAfterCalls = rnd.nextInt(6)
                    else -> {
                        p.wait(rnd.nextInt(600).toDouble())
                        val dirtyBefore = p.store.progress(book)?.dirty == true
                        val events = runCatching { p.sync() }.getOrDefault(emptyList())
                        val adopted = events.filterIsInstance<SyncEvent.Adopted>()
                        if (adopted.isNotEmpty()) {
                            assertFalse("seed $seed step $step took over despite a pending change", dirtyBefore)
                            expected = adopted.last().to
                            foreign = null
                        }
                    }
                }
                assertEquals("seed $seed step $step", expected, p.time(book), 0.01)
                // Within a second of the phone or of the last shared state it is no other position
                foreign?.let {
                    val known = listOf(p.time(book), p.store.progress(book)?.baseTime ?: 0.0)
                    if (p.abs.progress[book]!!.time != it) assertTrue("seed $seed step $step lost $it", known.any { k -> Math.abs(k - it) <= 1.0 })
                }
            }
            p.abs.offline = false
            p.abs.dropAfterCalls = -1
            p.sync()
            if (p.store.conflict(book) != null) p.keepPhone(book)
            p.sync()
            val last = p.sync()
            assertTrue("seed $seed $last", last.isEmpty())
            assertEquals("seed $seed", p.time(book), p.abs.progress[book]?.time ?: 0.0, 0.01)
            assertFalse(p.store.progress(book)?.dirty == true)
        }
    }
}

class RecorderTest {
    private val book = "book-1"

    @Test
    fun listeningTimeIsCountedAndALongPauseStartsANewSession() {
        val p = Phone()
        p.listen(book, 600.0)
        p.wait(60.0)
        p.listen(book, 300.0)
        var sessions = p.store.sessions(book)
        assertEquals(1, sessions.size)
        assertEquals(900.0, sessions[0].listened, 0.5)
        assertEquals(0.0, sessions[0].startTime, 0.01)
        assertEquals(900.0, sessions[0].time, 0.01)

        p.wait(Recorder.SESSION_GAP_MS / 1000.0 + 1)
        p.listen(book, 30.0)
        sessions = p.store.sessions(book)
        assertEquals(2, sessions.size)
        assertTrue(sessions[0].closed)
        assertEquals(30.0, sessions[1].listened, 0.5)
        assertEquals(900.0, sessions[1].startTime, 0.01)
    }

    @Test
    fun sleepOfTheDeviceIsNotListeningTime() {
        val p = Phone()
        p.recorder.onPlay(book, 0.0)
        p.clock.advance(3600.0)
        p.recorder.onTick(book, 5.0, 1000.0)
        assertEquals(Recorder.MAX_STEP_S, p.store.sessions(book).single().listened, 0.01)
    }

    @Test
    fun pausingWithoutAChangeMarksNothing() {
        val p = Phone()
        p.book(book)
        p.listen(book, 60.0)
        p.sync()
        val version = p.store.progress(book)!!.version
        p.recorder.onPause(book, 60.0, 36_000.0)
        p.recorder.onPause(book, 60.0, 36_000.0)
        assertEquals(version, p.store.progress(book)!!.version)
        assertFalse(p.store.progress(book)!!.dirty)
        assertEquals(1, p.store.history.count { it.note == Note.PAUSED })
    }

    /** The player still holds the old position while the sync took over a new one. Closing must not overwrite it. */
    @Test
    fun pausingWithoutPlayingDoesNotOverwriteAPositionTakenOver() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.otherWriter(book, 2400.0)
        p.sync()
        assertEquals(2400.0, p.time(book), 0.01)
        p.recorder.onPause(book, 600.0, 36_000.0)
        assertEquals(2400.0, p.time(book), 0.01)
        assertFalse(p.store.progress(book)!!.dirty)
    }

    /** A failed write costs neither position nor listening time, the next call makes up for both. */
    @Test
    fun aFailedWriteIsMadeUpFor() {
        val p = Phone()
        p.listen(book, 60.0, pause = false)
        p.clock.advance(5.0)
        p.store.failNext = true
        assertThrows(IllegalStateException::class.java) { p.recorder.onPause(book, 65.0, 36_000.0) }
        p.recorder.onPause(book, 65.0, 36_000.0)
        assertEquals(65.0, p.time(book), 0.01)
        assertEquals(65.0, p.store.sessions(book).single().listened, 0.01)
        assertEquals(65.0, p.store.heard.values.sum(), 0.01)

        p.store.failNext = true
        assertThrows(IllegalStateException::class.java) { p.recorder.onSeek(book, 65.0, 900.0, 36_000.0) }
        p.recorder.onPause(book, 900.0, 36_000.0)
        assertEquals(900.0, p.time(book), 0.01)
    }

    /** Seeking and listening on after three hours makes two sessions, the first ends where it ended. */
    @Test
    fun seekingAfterALongPauseDoesNotExtendTheOldSession() {
        val p = Phone()
        p.listen(book, 600.0)
        val end = p.store.sessions(book).single().updatedAt
        p.wait(3 * 3600.0)
        p.recorder.onSeek(book, 600.0, 5000.0, 36_000.0)
        p.listen(book, 60.0)
        val sessions = p.store.sessions(book)
        assertEquals(2, sessions.size)
        assertEquals(end, sessions[0].updatedAt)
        assertEquals(5000.0, sessions[1].startTime, 0.01)
    }

    @Test
    fun startingOverIsNoLongerFinished() {
        val p = Phone()
        p.book(book, duration = 300.0)
        p.listen(book, 298.0, duration = 300.0)
        p.sync()
        assertTrue(p.store.progress(book)!!.finished)
        p.recorder.onSeek(book, 298.0, 0.0, 300.0)
        assertFalse(p.store.progress(book)!!.finished)
    }

    @Test
    fun longJumpsAreInTheHistoryShortOnesAreNot() {
        val p = Phone()
        p.listen(book, 120.0)
        p.recorder.onSeek(book, 120.0, 110.0, 36_000.0)
        assertTrue(p.store.history.none { it.note == Note.SEEK })
        p.recorder.onSeek(book, 110.0, 4000.0, 36_000.0, Note.CHAPTER)
        val jump = p.store.history.single { it.note == Note.CHAPTER }
        assertEquals(110.0, jump.fromTime!!, 0.01)
        assertEquals(4000.0, jump.time, 0.01)
    }

    @Test
    fun errorStatusesAreIoExceptions() {
        assertTrue(ApiException(500, "x") is IOException)
    }

    /** The storage was full when the player gave the book away. From then on the database counts again. */
    @Test
    fun closingForgetsWhatCouldNotBeWritten() {
        val store = MemoryStore()
        val recorder = Recorder(store, { 1_000L }, { 0L }, { "s" })
        recorder.onPlay("a", 10.0)
        recorder.onTick("a", 10.0, 100.0)
        store.full = true
        assertTrue(runCatching { recorder.onPause("a", 20.0, 100.0) }.isFailure)
        assertEquals("a", recorder.unwritten)
        runCatching { recorder.close() }
        assertNull(recorder.unwritten)
        store.full = false
        recorder.onPause("a", 20.0, 100.0)
        assertEquals(10.0, store.progress("a")!!.time, 0.0)
    }

    /** As long as the position is not written the recorder says so, and the next pause makes up for it. */
    @Test
    fun aFullStorageIsMadeUpForLater() {
        val p = Phone()
        p.book(book)
        p.listen(book, 60.0)
        p.sync()
        assertNull(p.recorder.unwritten)
        p.store.full = true
        p.recorder.onPlay(book, 60.0)
        p.clock.advance(5.0)
        assertThrows(IllegalStateException::class.java) { p.recorder.onTick(book, 65.0, 36_000.0) }
        assertThrows(IllegalStateException::class.java) { p.recorder.onPause(book, 65.0, 36_000.0) }
        assertEquals(book, p.recorder.unwritten)
        assertFalse(p.store.progress(book)!!.dirty)
        p.store.full = false
        p.recorder.onPause(book, 65.0, 36_000.0)
        assertNull(p.recorder.unwritten)
        assertEquals(65.0, p.time(book), 0.01)

        // A long jump while paused
        p.store.full = true
        assertThrows(IllegalStateException::class.java) { p.recorder.onSeek(book, 65.0, 5000.0, 36_000.0) }
        assertEquals(book, p.recorder.unwritten)
        p.store.full = false
        p.recorder.onPause(book, 5000.0, 36_000.0)
        assertEquals(5000.0, p.time(book), 0.01)
        assertNull(p.recorder.unwritten)
    }

    /** A book that is not in the player has no next pause. The loaded one must not notice anything. */
    @Test
    fun aFailedMoveOfAnotherBookLeavesTheLoadedOneAlone() {
        val p = Phone()
        p.listen("other", 30.0)
        p.listen(book, 60.0, pause = false)
        p.store.full = true
        assertThrows(IllegalStateException::class.java) { p.recorder.onSeek("other", 30.0, 900.0, 36_000.0, loaded = false) }
        p.store.full = false
        assertNull(p.recorder.unwritten)
        p.clock.advance(5.0)
        p.recorder.onPause(book, 65.0, 36_000.0)
        assertEquals(65.0, p.time(book), 0.01)
        assertEquals(30.0, p.time("other"), 0.01)
    }

    /** An incomplete list sends no book back to the start while the server still knows its position. */
    @Test
    fun anEmptyListResetsNothing() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.emptyList = true
        p.sync()
        assertEquals(600.0, p.time(book), 0.01)
        assertEquals(600.0, p.abs.progress[book]!!.time, 0.01)
        // It was really deleted there, so the phone follows
        p.abs.progress.clear()
        p.sync()
        assertEquals(0.0, p.time(book), 0.01)
    }

    /** Position and history belong together. If there is no room for the entry, the old position stays. */
    @Test
    fun aPositionFromTheServerIsAlwaysInTheHistory() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.abs.otherWriter(book, 2400.0)
        p.store.full = true
        assertThrows(IllegalStateException::class.java) { p.sync() }
        assertEquals(600.0, p.time(book), 0.01)
        p.store.full = false
        p.sync()
        val noted = p.store.history.single { it.note == Note.FROM_SERVER }
        assertEquals(600.0, noted.fromTime!!, 0.01)
        assertEquals(2400.0, noted.time, 0.01)
        assertEquals(2400.0, p.time(book), 0.01)
    }

    /** Somebody sets the clock back after a report. What is heard after that still reaches the server. */
    @Test
    fun aClockSetBackLosesNoListeningTime() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.sync()
        p.clock.now -= 600_000
        p.listen(book, 120.0)
        p.sync()
        assertEquals(720.0, p.abs.sessions.values.sumOf { it.listened }, 0.01)
    }

    /** Somebody signs out while a sync still runs. It must not create the book again at position 0. */
    @Test
    fun aSyncThatEndsAfterDeletingCreatesNothing() {
        val p = Phone()
        p.book(book)
        p.listen(book, 600.0)
        p.abs.afterSession = { p.store.rows.clear() }
        p.sync()
        assertNull(p.store.progress(book))
    }
}
