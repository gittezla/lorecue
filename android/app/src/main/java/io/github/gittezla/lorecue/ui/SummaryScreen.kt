package io.github.gittezla.lorecue.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.Summaries
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.core.SummaryEstimate
import io.github.gittezla.lorecue.data.ReadJson
import java.util.Locale

/** How far the server is with the summaries of a book, as a line of text and a bar. */
internal class SummaryNotice(private val ctx: Context) {
    private val text = ctx.text(type = Type.LABEL, color = R.color.ink_muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val line = ProgressLine(ctx)

    val view: View = ctx.column {
        add(text)
        add(line, top = 10)
    }

    /** [reached] is false if the server did not answer just now, so the numbers may be old. */
    fun show(now: Summaries?, reached: Boolean = true) {
        val said = when {
            !reached -> ctx.getString(R.string.follow_offline)
            now?.state == Summaries.State.WAITING -> ctx.getString(R.string.follow_waiting)
            else -> ctx.resources.getQuantityString(R.plurals.summaries_done, now?.chapters ?: 0, now?.done ?: 0, now?.chapters ?: 0)
        }
        if (text.text.toString() != said) text.text = said
        line.fraction = if (now == null || now.chapters <= 0) 0f else now.done.toFloat() / now.chapters
    }
}

/**
 * How to get the summaries of a book. It says what they are good for and offers the two ways, the AI of the server with
 * an estimate of the price, and a coding agent with the user's own plan.
 */
internal class SummaryScreen(host: Shell, private val key: String, private val title: String, private val author: String) : Screen(host) {
    override val showsMini = false

    private var estimate: SummaryEstimate? = null
    private var problem = ""
    private var starting = false
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.summaries_title), { host.onBack() }))
        add(page, MATCH, 0, weight = 1f)
    }

    /** Also after another model or provider was chosen, so the price is asked for again. */
    override fun onShow() {
        estimate = null
        problem = ""
        render()
        if (lorecue.prefs.summaryAccess != SummaryAccess.START) return
        host.background({ runCatching { ReadJson.estimate(lorecue.lore.estimate(key)) } }) { result ->
            result.onSuccess { estimate = it }.onFailure { problem = ctx.said(it) }
            if (host.isCurrent(this)) render()
        }
    }

    private fun render() {
        page.content.removeAllViews()
        page.content.apply {
            add(ctx.text(title, Type.BOOK_TITLE), top = 4, bottom = 16)
            add(ctx.rows(
                ctx.item(s(R.string.gain_chapters), s(R.string.gain_chapters_text), R.drawable.ic_story),
                ctx.item(s(R.string.gain_names), s(R.string.gain_names_text), R.drawable.ic_person),
                ctx.item(s(R.string.gain_spoilers), s(R.string.gain_spoilers_text), R.drawable.ic_check),
            ))
            add(ctx.heading(s(R.string.way_server)), top = 28)
            if (lorecue.prefs.summaryAccess == SummaryAccess.START) byServer() else {
                add(ctx.text(s(R.string.way_server_no_key), Type.LABEL, R.color.ink_muted), top = 4)
                add(ctx.button(s(R.string.way_server_set_up), Kind.FILLED) { host.open(AiScreen(host)) }, top = 14)
            }
            add(ctx.heading(s(R.string.way_agent)), top = 32)
            add(ctx.text(s(R.string.way_agent_text), Type.LABEL, R.color.ink_muted), top = 4)
            add(ctx.row {
                add(ctx.button(s(R.string.way_agent_copy)) { copy() }, 0, WRAP, weight = 1f)
                add(ctx.button(s(R.string.way_agent_send)) { send() }, 0, WRAP, weight = 1f, start = 8)
            }, top = 14)
            add(ctx.text(s(R.string.way_agent_hint), Type.SMALL, R.color.ink_muted), top = 10)
        }
    }

    private fun LinearLayout.byServer() {
        val e = estimate
        if (e == null) {
            if (problem.isNotEmpty()) add(ctx.text(problem, Type.LABEL, R.color.danger), top = 6)
            add(ctx.rows(ctx.item(s(R.string.ai_title), if (problem.isEmpty()) s(R.string.summaries_counting) else "", value = s(R.string.change)) { host.open(AiScreen(host, key)) }), top = 12)
            return
        }
        val chapters = ctx.resources.getQuantityString(R.plurals.summaries_chapters, e.chapters, e.chapters)
        val usd = e.usd
        add(ctx.rows(
            ctx.item(e.provider, e.model, value = s(R.string.change)) { host.open(AiScreen(host, key)) },
            ctx.item(
                s(R.string.summaries_cost), s(R.string.summaries_cost_text, chapters, if (usd != null) dollars(e.limit) else s(R.string.summaries_tokens, thousands(e.limit))),
                value = if (usd != null) s(R.string.summaries_about, dollars(usd)) else s(R.string.summaries_tokens, thousands(e.tokens.toDouble())),
            ),
            ctx.item(s(R.string.summaries_on_server), s(R.string.summaries_on_server_text)),
        ), top = 12)
        if (problem.isNotEmpty()) add(ctx.text(problem, Type.LABEL, R.color.danger).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, top = 12)
        add(ctx.button(s(R.string.summaries_start), Kind.FILLED) { start(e) }.apply { isEnabled = !starting && e.chapters > 0 }, top = 14)
        add(ctx.text(
            listOfNotNull(
                s(R.string.summaries_paid, e.provider),
                if (e.leftOut > 0) ctx.resources.getQuantityString(R.plurals.summaries_left_out, e.leftOut, e.leftOut) else null,
            ).joinToString(" "),
            Type.SMALL, R.color.ink_muted,
        ), top = 10)
    }

    private fun start(e: SummaryEstimate) {
        starting = true
        problem = ""
        render()
        host.background({ runCatching { lorecue.lore.makeSummaries(key, e.limit, e.usd != null) }.also { lorecue.read.refreshList() } }) { result ->
            starting = false
            result.onSuccess {
                host.toast(R.string.summaries_started)
                host.onBackFrom(this)
            }.onFailure {
                problem = ctx.said(it)
                if (host.isCurrent(this)) render()
            }
        }
    }

    private fun instructions(): String {
        val url = lorecue.prefs.loreUrl.trimEnd('/')
        return s(R.string.agent_instructions, title, author.ifBlank { s(R.string.agent_unknown_author) }, url)
    }

    private fun copy() {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(s(R.string.app_name), instructions()))
        // Newer versions of Android say it themselves
        if (Build.VERSION.SDK_INT < 33) host.toast(R.string.copied)
    }

    private fun send() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, instructions())
        runCatching { ctx.startActivity(Intent.createChooser(send, null)) }
    }
}

internal fun Shell.stopSummaries(job: String, done: () -> Unit) {
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.summaries_stop_title)
        .setMessage(R.string.summaries_stop_text)
        .setNegativeButton(R.string.summaries_keep, null)
        .setPositiveButton(R.string.summaries_stop) { _, _ ->
            background({ runCatching { lorecue.lore.stopSummaries(job) }.also { lorecue.read.refreshList() } }) { result ->
                result.onSuccess { done() }.onFailure { toast(context.said(it)) }
            }
        }.show()
}

/** The words of the server, if it said something. */
internal fun Context.said(error: Throwable): String = when {
    error !is ApiException || error.code <= 0 -> getString(R.string.follow_offline)
    else -> error.message ?: getString(R.string.follow_offline)
}

internal fun dollars(usd: Double) = String.format(Locale.ENGLISH, "$%.2f", usd)

private fun thousands(tokens: Double) = String.format(Locale.ENGLISH, "%,d", (tokens / 1000).toLong().coerceAtLeast(1) * 1000)
