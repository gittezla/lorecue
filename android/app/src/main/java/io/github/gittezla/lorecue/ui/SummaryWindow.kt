package io.github.gittezla.lorecue.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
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
 * Has the summaries of a book made. The window says what that means and what it would cost, and nothing starts before
 * the user has set a budget. [done] is called when the server has started.
 */
internal fun Shell.offerSummaries(key: String, done: () -> Unit) =
    if (lorecue.prefs.summaryAccess == SummaryAccess.START) askBudget(key, done) else explainSummaries()

/** No AI is set up on the server. */
private fun Shell.explainSummaries() {
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.summaries_make)
        .setMessage(R.string.summaries_no_key)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.summaries_setup) { _, _ ->
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, "${lorecue.prefs.loreUrl}/setup#ai".toUri()))
            } catch (_: ActivityNotFoundException) {
                toast(R.string.no_browser)
            }
        }.show()
}

private fun Shell.askBudget(key: String, done: () -> Unit) {
    val ctx = context
    val why = ctx.text(type = Type.LABEL).apply { visibility = View.GONE }
    val price = ctx.text(ctx.getString(R.string.summaries_counting), Type.LABEL).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    val field = ctx.field("", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL).apply { visibility = View.GONE }
    val limit = ctx.text(ctx.getString(R.string.summaries_limit_text), Type.SMALL, R.color.ink_muted).apply { visibility = View.GONE }
    val problem = ctx.text(type = Type.LABEL, color = R.color.danger).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val dialog = MaterialAlertDialogBuilder(ctx)
        .setTitle(R.string.summaries_make)
        .setView(Page(ctx, bottom = 4).apply {
            content.apply {
                // The price and the budget come first, so that they are in sight on a small phone as well
                add(price, top = 12, start = 4, end = 4)
                add(field, top = 12, start = 4, end = 4)
                add(limit, top = 8, start = 4, end = 4)
                add(problem, top = 12, start = 4, end = 4)
                add(why, top = 16, start = 4, end = 4)
            }
        })
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.summaries_start, null)
        .show()
    val start = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    start.isEnabled = false

    fun open() = dialog.isShowing && isAttachedToWindow
    fun fail(error: Throwable) {
        problem.text = said(error)
        problem.visibility = View.VISIBLE
    }

    fun offer(e: SummaryEstimate) {
        val priced = e.usd != null
        val chapters = ctx.resources.getQuantityString(R.plurals.summaries_chapters, e.chapters, e.chapters)
        why.text = listOfNotNull(
            ctx.getString(R.string.summaries_why, e.provider),
            if (e.leftOut > 0) ctx.resources.getQuantityString(R.plurals.summaries_left_out, e.leftOut, e.leftOut) else null,
        ).joinToString("\n\n")
        why.visibility = View.VISIBLE
        price.text =
            if (e.usd != null) ctx.getString(R.string.summaries_price, dollars(e.usd), chapters, e.model)
            else ctx.getString(R.string.summaries_tokens, String.format(Locale.ENGLISH, "%,d", e.tokens), chapters, e.model)
        field.hint = ctx.getString(if (priced) R.string.summaries_limit else R.string.summaries_limit_tokens)
        field.editText?.setText(String.format(Locale.ROOT, if (priced) "%.2f" else "%.0f", e.budget))
        for (v in listOf(field, limit)) v.visibility = View.VISIBLE
        start.isEnabled = true
        start.setOnClickListener {
            val budget = field.editText?.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it > 0 }
            if (budget == null) {
                field.error = ctx.getString(R.string.summaries_limit_wrong)
                return@setOnClickListener
            }
            field.error = null
            problem.visibility = View.GONE
            start.isEnabled = false
            background({ runCatching { lorecue.lore.makeSummaries(key, budget, priced) }.also { lorecue.read.refreshList() } }) { result ->
                result.onSuccess {
                    if (dialog.isShowing) dialog.dismiss()
                    toast(R.string.summaries_started)
                    done()
                }.onFailure {
                    if (!open()) return@onFailure
                    fail(it)
                    start.isEnabled = true
                }
            }
        }
    }
    background({ runCatching { ReadJson.estimate(lorecue.lore.estimate(key)) } }) { result ->
        if (!open()) return@background
        result.onSuccess(::offer).onFailure {
            price.visibility = View.GONE
            fail(it)
        }
    }
}

internal fun Shell.stopSummaries(job: String, done: () -> Unit) {
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.summaries_stop_title)
        .setMessage(R.string.summaries_stop_text)
        .setNegativeButton(R.string.summaries_keep, null)
        .setPositiveButton(R.string.summaries_stop) { _, _ ->
            background({ runCatching { lorecue.lore.stopSummaries(job) }.also { lorecue.read.refreshList() } }) { result ->
                result.onSuccess { done() }.onFailure { toast(said(it)) }
            }
        }.show()
}

/** The words of the server, if it said something. */
private fun Shell.said(error: Throwable): String =
    (error as? ApiException)?.takeIf { it.code > 0 }?.message ?: context.getString(R.string.follow_offline)

private fun dollars(usd: Double) = String.format(Locale.ENGLISH, "$%.2f", usd)
