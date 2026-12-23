package io.github.gittezla.lorecue.ui

import android.view.View
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.HistoryEntry
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.TimeText

/** Earlier positions of an audiobook, so that no jump and no sync loses a place for good. */
internal class HistoryScreen(host: Shell, private val itemId: String, title: String) : Screen(host) {
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.position_history), { host.onBack() }))
        page.content.add(ctx.text(title, Type.LABEL, R.color.ink_muted))
        page.content.add(ctx.text(s(R.string.position_history_hint), Type.LABEL, R.color.ink_muted), top = 4, bottom = 8)
        add(page, MATCH, 0, weight = 1f)
    }

    private val fixed = page.content.childCount

    override fun onShow() = host.background({ lorecue.db.history(itemId) }) { show(it) }

    override fun onDataChanged() = onShow()

    private fun show(entries: List<HistoryEntry>) = page.content.run {
        removeViews(fixed, childCount - fixed)
        if (entries.isEmpty()) add(ctx.text(s(R.string.position_history_empty), Type.BODY), top = 8)
        for (e in entries) {
            val from = e.fromTime?.let { s(R.string.history_from, TimeText.clock(it)) }
            add(ctx.item(TimeText.clock(e.time), listOfNotNull(s(e.note.label), from, ctx.dayTime(e.at)).joinToString(SEPARATOR)) {
                host.moveTo(itemId, e.time, Note.FROM_HISTORY)
                host.toast(s(R.string.history_moved, TimeText.clock(e.time)))
            })
        }
    }
}

private val Note.label: Int
    get() = when (this) {
        Note.PAUSED -> R.string.note_paused
        Note.SEEK -> R.string.note_seek
        Note.CHAPTER -> R.string.note_chapter
        Note.FROM_TEXT -> R.string.note_from_text
        Note.FROM_HISTORY -> R.string.note_from_history
        Note.FROM_SERVER -> R.string.note_from_server
        Note.PHONE_POSITION -> R.string.note_phone_position
        Note.SERVER_POSITION -> R.string.note_server_position
        Note.UNDO -> R.string.note_undo
        Note.MARKED_FINISHED -> R.string.note_marked_finished
        Note.RESTARTED -> R.string.note_restarted
    }
