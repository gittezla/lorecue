package io.github.gittezla.lorecue.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** Calendar days as "2026-12-07", the way Audiobookshelf keeps them in its listening statistics. */
object Days {
    private val shape = Regex("""\d{4}-\d{2}-\d{2}""")

    fun of(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()

    /** English day of the week ("Monday"), as the server expects it in a listening session. */
    fun weekday(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(at).atZone(zone).dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)

    fun valid(day: String): Boolean = shape.matches(day) && runCatching { LocalDate.parse(day) }.isSuccess
}

/**
 * Listening time per day, in seconds.
 *
 * There are two sources: what this phone counted itself (available at once and offline) and the server's
 * statistics (which also cover other devices, but only what has been reported). For each day the larger value
 * counts. Adding them up would be wrong, because the server already includes the sessions reported by this app.
 */
class ListenStats private constructor(private val days: Map<String, Double>) {

    data class Month(val month: String, val seconds: Double, val daysHeard: Int)

    val total: Double = days.values.sum()

    fun day(day: String): Double = days[day] ?: 0.0

    /** [month] as "2026-12". */
    fun month(month: String): Double = days.entries.filter { it.key.startsWith("$month-") }.sumOf { it.value }

    /** All months with listening time, the latest first. */
    fun months(): List<Month> =
        days.entries.groupBy { it.key.substring(0, 7) }
            .map { (month, entries) -> Month(month, entries.sumOf { it.value }, entries.size) }
            .sortedByDescending { it.month }

    /** The last [count] calendar days up to [today], today first; days without listening are 0. */
    fun lastDays(today: String, count: Int): List<Pair<String, Double>> {
        val end = LocalDate.parse(today)
        return (0 until count).map { end.minusDays(it.toLong()).toString() }.map { it to day(it) }
    }

    companion object {
        fun combine(local: Map<String, Double>, server: Map<String, Double>): ListenStats {
            val days = HashMap<String, Double>()
            for (source in listOf(local, server)) {
                for ((day, seconds) in source) {
                    if (!Days.valid(day) || seconds.isNaN() || seconds <= 0.0) continue
                    days[day] = maxOf(days[day] ?: 0.0, seconds)
                }
            }
            return ListenStats(days)
        }
    }
}
