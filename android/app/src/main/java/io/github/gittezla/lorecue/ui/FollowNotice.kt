package io.github.gittezla.lorecue.ui

import android.content.Context
import android.view.View
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.ReadAlong
import io.github.gittezla.lorecue.core.TimeText

/** How far the server is with a book that cannot be read along with yet, as a line of text and a bar. */
internal class FollowNotice(private val ctx: Context) {
    private val text = ctx.text(type = Type.LABEL, color = R.color.ink_muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val line = ProgressLine(ctx)

    val view: View = ctx.column {
        add(text)
        add(line, top = 10)
    }

    /** [reached] is false if the server did not answer just now, so the numbers may be old. */
    fun show(now: ReadAlong?, reached: Boolean = true) {
        val said = if (reached) words(ctx, now) else ctx.getString(R.string.follow_offline)
        if (text.text.toString() != said) text.text = said
        line.fraction = (now?.percent ?: 0) / 100f
    }

    companion object {
        /** The app asks this often while somebody is looking. */
        const val ASK_MS = 15_000L

        fun words(ctx: Context, now: ReadAlong?): String = when (now?.state) {
            ReadAlong.State.RUNNING ->
                if (now.secondsLeft > 0) ctx.getString(R.string.follow_running_left, now.percent, TimeText.span(now.secondsLeft.coerceAtLeast(60).toDouble()))
                else ctx.getString(R.string.percent_done, now.percent)
            ReadAlong.State.PAUSED -> ctx.getString(R.string.follow_paused)
            ReadAlong.State.STOPPED -> ctx.getString(R.string.follow_stopped)
            ReadAlong.State.BUILDING, ReadAlong.State.READY -> ctx.getString(R.string.follow_building)
            else -> ctx.getString(R.string.follow_waiting)
        }
    }
}

/**
 * Somebody wants to read along with a book the server is still working on. A window says why that takes a while and how
 * far it is, keeps the numbers up to date, and offers to start as soon as the book is ready.
 */
internal fun Shell.explainFollow(itemId: String) {
    val notice = FollowNotice(context).apply { show(lorecue.read.entryForItem(itemId)?.readAlong) }
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.follow_title)
        .setView(context.column {
            setPadding(context.dp(24), context.dp(12), context.dp(24), context.dp(4))
            add(context.text(context.getString(R.string.follow_why), Type.LABEL))
            add(notice.view, top = 16)
            add(context.text(context.getString(R.string.follow_meanwhile), Type.LABEL), top = 16)
        })
        .setNegativeButton(R.string.follow_just_read) { _, _ -> read(itemId) }
        .setPositiveButton(R.string.ok, null)
        .show()

    fun ask() {
        // A window of an activity that is gone still counts as showing
        if (!dialog.isShowing || !isAttachedToWindow) return
        background({ lorecue.read.refreshList() }) { reached ->
            if (!dialog.isShowing || !isAttachedToWindow) return@background
            val entry = lorecue.read.entryForItem(itemId)
            if (entry?.timed == true) {
                dialog.dismiss()
                offerFollow(itemId)
            } else {
                notice.show(entry?.readAlong, reached)
                postDelayed({ ask() }, FollowNotice.ASK_MS)
            }
        }
    }
    ask()
}

private fun Shell.offerFollow(itemId: String) {
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.follow_ready)
        .setNegativeButton(R.string.not_now, null)
        .setPositiveButton(R.string.listen_and_read) { _, _ -> listenAndRead(itemId) }
        .show()
}
