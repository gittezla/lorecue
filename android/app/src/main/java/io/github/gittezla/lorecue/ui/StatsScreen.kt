package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Days
import io.github.gittezla.lorecue.core.ListenStats
import io.github.gittezla.lorecue.core.TimeText
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Listening time by day and month. */
internal class StatsScreen(host: Shell) : Screen(host) {
    override val route = "stats"

    private var loading = false
    private var ticks = 0
    private val today = value()
    private val week = value()
    private val month = value()
    private val total = value()
    private val chart = DayChart(ctx)
    private val months = ctx.column()
    private val source = ctx.text(type = Type.SMALL, color = R.color.ink_muted)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.statistics), { host.onBack() }))
        val page = Page(ctx)
        page.content.apply {
            add(pair(R.string.stats_today, today, R.string.stats_week, week), top = 8)
            add(pair(R.string.stats_month, month, R.string.stats_total, total), top = 10)
            add(ctx.heading(s(R.string.stats_days)), top = 28)
            add(chart, MATCH, ctx.dp(150), top = 12)
            add(ctx.heading(s(R.string.stats_months)), top = 28, bottom = 4)
            add(months)
            add(source, top = 20)
        }
        add(page, MATCH, 0, weight = 1f)
    }

    private fun value() = ctx.text(type = Type.SCREEN_TITLE, lines = 1)

    private fun pair(a: Int, first: TextView, b: Int, second: TextView): LinearLayout = ctx.row {
        // Beside each other the numbers would be cut off on a small phone with large type
        if (ctx.tight) orientation = LinearLayout.VERTICAL
        for ((label, value) in listOf(a to first, b to second)) add(ctx.column {
            background = ctx.panel()
            pad(14, 12)
            add(ctx.text(s(label), Type.SMALL, R.color.ink_muted))
            add(value, top = 2)
        }, if (ctx.tight) MATCH else 0, WRAP, weight = if (ctx.tight) 0f else 1f, start = if (value === second && !ctx.tight) 10 else 0, top = if (value === second && ctx.tight) 10 else 0)
    }

    override fun onShow() {
        render()
        if (loading) return
        loading = true
        host.background({ lorecue.refreshStats(60_000) }) { fresh ->
            loading = false
            if (fresh) render()
        }
    }

    override fun onDataChanged() = render()

    /** Today's value grows during playback. */
    override fun onTick() {
        if (++ticks % 20 == 0) render()
    }

    private fun render() = host.background({ runCatching { lorecue.stats() }.getOrNull() }) { stats -> if (stats != null) show(stats, Days.of(System.currentTimeMillis())) }

    private fun show(stats: ListenStats, day: String) {
        today.text = heard(stats.day(day))
        week.text = heard(stats.lastDays(day, 7).sumOf { it.second })
        month.text = heard(stats.month(day.substring(0, 7)))
        total.text = heard(stats.total)
        chart.show(stats.lastDays(day, 14).asReversed().map { (d, seconds) -> LocalDate.parse(d) to seconds })
        months.removeAllViews()
        val list = stats.months()
        if (list.isEmpty()) months.add(ctx.text(s(R.string.stats_empty), Type.LABEL, R.color.ink_muted), top = 4)
        for (m in list) months.add(ctx.item(MONTH.format(YearMonth.parse(m.month)), n(R.plurals.stats_days_heard, m.daysHeard), value = heard(m.seconds)))
        val at = lorecue.prefs.statsLoadedAt
        source.text = if (at > 0) s(R.string.stats_source, ctx.dayTime(at)) else s(R.string.stats_source_phone)
    }

    /** Whole minutes; a statistic does not need seconds. */
    private fun heard(seconds: Double): String = if (seconds < 60) "0 min" else TimeText.span(seconds)

    private companion object {
        val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)
    }
}

/** One bar for each day, the day of the week below, and a line for the longest day. */
internal class DayChart(context: Context) : View(context) {
    private var days: List<Pair<LocalDate, Double>> = emptyList()
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.accent) }
    private val line = Paint().apply { color = context.getColor(R.color.line) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ink_muted)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }

    fun show(list: List<Pair<LocalDate, Double>>) {
        days = list
        contentDescription = list.filter { it.second >= 60 }.joinToString(", ") { (day, seconds) -> "${DAY.format(day)} ${TimeText.span(seconds)}" }
            .ifEmpty { context.getString(R.string.stats_empty) }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (days.isEmpty()) return
        val text = label.textSize
        val top = text * 1.5f
        val bottom = height - text * 1.7f
        val most = days.maxOf { it.second }
        canvas.drawRect(0f, bottom, width.toFloat(), bottom + context.dp(1), line)
        if (most >= 60) {
            canvas.drawRect(0f, top, width.toFloat(), top + context.dp(1), line)
            label.textAlign = Paint.Align.LEFT
            canvas.drawText(TimeText.span(most), 0f, top - text * 0.4f, label)
        }
        val step = width.toFloat() / days.size
        val wide = (step * 0.62f).coerceAtMost(context.dp(22).toFloat())
        val corner = context.dp(2).toFloat()
        label.textAlign = Paint.Align.CENTER
        days.forEachIndexed { i, (day, seconds) ->
            val x = step * (i + 0.5f)
            if (most > 0 && seconds > 0) {
                val high = ((bottom - top) * (seconds / most)).toFloat().coerceAtLeast(context.dp(2).toFloat())
                canvas.drawRoundRect(x - wide / 2, bottom - high, x + wide / 2, bottom, corner, corner, bar)
            }
            canvas.drawText(LETTER.format(day).take(1), x, height - text * 0.35f, label)
        }
    }

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH)
        val LETTER: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH)
    }
}
