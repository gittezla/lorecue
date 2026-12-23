package io.github.gittezla.lorecue

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import io.github.gittezla.lorecue.core.Days
import io.github.gittezla.lorecue.core.ListenSession
import io.github.gittezla.lorecue.core.ListenStats
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.data.Db
import io.github.gittezla.lorecue.net.AbsJson
import io.github.gittezla.lorecue.net.DeviceInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.ZoneId
import java.time.ZoneOffset

/** Listening statistics from the phone and the server, by day and month. */
class StatsTest {
    @Test
    fun forEachDayTheLargerValueCounts() {
        val stats = ListenStats.combine(
            local = mapOf("2026-12-07" to 1800.0, "2026-12-06" to 600.0),
            server = mapOf("2026-12-07" to 1200.0, "2026-12-06" to 900.0, "2026-11-30" to 3600.0),
        )
        assertEquals("not everything has been reported yet", 1800.0, stats.day("2026-12-07"), 0.001)
        assertEquals("another device was used too", 900.0, stats.day("2026-12-06"), 0.001)
        assertEquals("from before the app was installed", 3600.0, stats.day("2026-11-30"), 0.001)
        assertEquals(0.0, stats.day("2026-12-05"), 0.001)
        assertEquals(6300.0, stats.total, 0.001)
    }

    @Test
    fun monthsLatestFirst() {
        val stats = ListenStats.combine(mapOf("2026-12-07" to 100.0, "2026-12-01" to 50.0), mapOf("2026-11-30" to 300.0, "2025-12-31" to 7.0))
        assertEquals(150.0, stats.month("2026-12"), 0.001)
        assertEquals(300.0, stats.month("2026-11"), 0.001)
        assertEquals(0.0, stats.month("2026-10"), 0.001)
        val months = stats.months()
        assertEquals(listOf("2026-12", "2026-11", "2025-12"), months.map { it.month })
        assertEquals(2, months[0].daysHeard)
        assertEquals(150.0, months[0].seconds, 0.001)
    }

    @Test
    fun lastDaysHaveGapsAndCrossMonths() {
        val days = ListenStats.combine(mapOf("2026-12-01" to 60.0, "2026-11-29" to 30.0), emptyMap()).lastDays("2026-12-01", 4)
        assertEquals(listOf("2026-12-01", "2026-11-30", "2026-11-29", "2026-11-28"), days.map { it.first })
        assertEquals(listOf(60.0, 0.0, 30.0, 0.0), days.map { it.second })
    }

    @Test
    fun nonsenseFromTheServerIsSkipped() {
        val stats = ListenStats.combine(emptyMap(), mapOf("no-day" to 50.0, "2026-13-40" to 50.0, "2026-12-07" to -5.0, "2026-12-06" to Double.NaN))
        assertEquals(0.0, stats.total, 0.001)
        assertTrue(stats.months().isEmpty())
    }

    @Test
    fun aDayFollowsTheTimeZoneOfThePhone() {
        val lateEvening = 1_796_684_400_000L // 23:00 UTC on the 7th, already the 8th in Berlin
        assertEquals("2026-12-07", Days.of(lateEvening, ZoneOffset.UTC))
        assertEquals("2026-12-08", Days.of(lateEvening, ZoneId.of("Europe/Berlin")))
        assertEquals("Monday", Days.weekday(lateEvening, ZoneOffset.UTC))
        assertEquals("Tuesday", Days.weekday(lateEvening, ZoneId.of("Europe/Berlin")))
    }

    @Test
    fun readsTheStatisticsOfTheServer() {
        val body = """{"totalTime":5400,"items":{},"days":{"2026-12-07":1800,"2026-12-06":"3600","junk":5,"2026-12-05":0},"today":1800}"""
        assertEquals(mapOf("2026-12-07" to 1800.0, "2026-12-06" to 3600.0), AbsJson.listeningDays(body))
        assertTrue(AbsJson.listeningDays("""{"totalTime":0}""").isEmpty())
    }

    @Test
    fun aSessionNamesItsDay() {
        val s = ListenSession("s1", "item", startedAt = 1_796_650_000_000L, updatedAt = 1_796_650_600_000L, listened = 600.0, startTime = 0.0, time = 600.0)
        val json = JSONObject(AbsJson.session(s, null, "user", DeviceInfo("device", "Maker", "Model", 36, "0.1.0")))
        assertEquals(Days.of(s.startedAt), json.getString("date"))
        assertEquals(Days.weekday(s.startedAt), json.getString("dayOfWeek"))
        assertEquals(600, json.getInt("timeListening"))
    }
}

/** The recorder counts listening time per day, and a session belongs to exactly one day. */
class RecorderDayTest {
    private val book = "book-1"

    @Test
    fun listeningIsAddedToTheDay() {
        val p = Phone()
        p.listen(book, 600.0)
        p.wait(120.0)
        p.listen(book, 300.0)
        assertEquals(mapOf("2026-12-07" to 900.0), p.store.heard.mapValues { Math.round(it.value).toDouble() })
    }

    @Test
    fun pausesAndSeekingDoNotCount() {
        val p = Phone()
        p.listen(book, 60.0)
        p.wait(3600.0)
        p.recorder.onSeek(book, 60.0, 5000.0, 36_000.0)
        assertEquals(60.0, p.store.heard.values.sum(), 0.5)
    }

    @Test
    fun midnightStartsANewSession() {
        // The clock of the tests starts at 13:26:40 UTC, which leaves 38,000 seconds until midnight
        val p = Phone()
        p.wait(38_000.0 - 600.0)
        p.listen(book, 1800.0)
        val sessions = p.store.sessions(book)
        assertEquals(2, sessions.size)
        assertTrue(sessions[0].closed)
        assertFalse(sessions[1].closed)
        assertEquals("2026-12-07", Days.of(sessions[0].startedAt, ZoneOffset.UTC))
        assertEquals("2026-12-08", Days.of(sessions[1].startedAt, ZoneOffset.UTC))
        assertEquals(600.0, sessions[0].listened, 5.0)
        assertEquals(1200.0, sessions[1].listened, 5.0)
        assertEquals(600.0, sessions[1].startTime, 5.0)
        // The phone counts the same as the sessions, and so the same as the server
        assertEquals(sessions[0].listened, p.store.heard["2026-12-07"]!!, 0.001)
        assertEquals(sessions[1].listened, p.store.heard["2026-12-08"]!!, 0.001)
        assertEquals(1800.0, p.store.heard.values.sum(), 0.5)
    }

    /** The server files a session under the day of its last change. It still counts the same days as the phone. */
    @Test
    fun theServerCountsTheSameDaysAcrossMidnight() {
        val p = Phone()
        p.book(book)
        p.wait(38_000.0 - 600.0)
        repeat(36) {
            p.listen(book, 50.0, pause = false)
            p.sync()
        }
        p.listen(book, 5.0)
        p.sync()
        val server = p.abs.daysHeard()
        assertEquals(setOf("2026-12-07", "2026-12-08"), server.keys)
        for ((day, seconds) in server) assertEquals(day, p.store.heard.getValue(day), seconds, 0.5)
    }

    @Test
    fun seekingAfterMidnightDoesNotMoveTheDayBefore() {
        val p = Phone()
        p.book(book)
        p.wait(38_000.0 - 300.0)
        p.listen(book, 120.0)
        p.sync()
        p.wait(240.0)
        p.recorder.onSeek(book, 120.0, 4000.0, 36_000.0)
        p.sync()
        assertEquals(setOf("2026-12-07"), p.abs.daysHeard().keys)
    }

    @Test
    fun listeningOnAfterMidnightStartsANewSession() {
        val p = Phone()
        p.wait(38_000.0 - 300.0)
        p.listen(book, 120.0)
        p.wait(240.0) // a short pause across midnight, shorter than the gap between sessions
        p.listen(book, 120.0)
        assertEquals(2, p.store.sessions(book).size)
        assertEquals(120.0, p.store.heard["2026-12-07"]!!, 0.5)
        assertEquals(120.0, p.store.heard["2026-12-08"]!!, 0.5)
    }
}

/** The statistics in the database. */
@RunWith(RobolectricTestRunner::class)
class StatsDbTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun countsReadsAndDeletes() {
        val db = Db(context, null)
        db.addHeard("2026-12-07", 5.0)
        db.addHeard("2026-12-07", 4.5)
        db.addHeard("2026-12-06", 60.0)
        assertEquals(mapOf("2026-12-07" to 9.5, "2026-12-06" to 60.0), db.heardDays())
        db.saveServerDays(mapOf("2026-12-07" to 100.0, "2026-11-01" to 7.0))
        db.saveServerDays(mapOf("2026-12-07" to 120.0))
        assertEquals(mapOf("2026-12-07" to 120.0), db.serverDays())
        db.wipe()
        assertTrue(db.heardDays().isEmpty())
        assertTrue(db.serverDays().isEmpty())
        db.close()
    }

    @Test
    fun finishedOnlyHoldsAtTheEnd() {
        val db = Db(context, null)
        db.record("item", 5995.0, 6000.0, 1, null)
        db.commitSynced("item", db.progress("item")!!.version, ServerProgress(5995.0, 6000.0, 1, true))
        assertTrue(db.progress("item")!!.finished)
        db.record("item", 5996.0, 6000.0, 2, null)
        assertTrue(db.progress("item")!!.finished)
        db.record("item", 0.0, 6000.0, 3, null)
        assertFalse(db.progress("item")!!.finished)
        assertEquals(setOf("item"), db.pendingItems())
        db.close()
    }
}
