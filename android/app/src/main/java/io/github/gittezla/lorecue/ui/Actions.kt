package io.github.gittezla.lorecue.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.sync.SyncReason

/** The page of the project, with the guide, new versions and the place to report a problem. */
internal const val PROJECT = "https://github.com/gittezla/lorecue"

/** Opens an address in the browser. */
internal fun Shell.openPage(address: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, address.toUri()))
    } catch (_: ActivityNotFoundException) {
        toast(R.string.no_browser)
    }
}

/* The three ways to use a book. Reading and listening in parallel is reading while the audio plays. */

/** Listen only. */
internal fun Shell.listen(itemId: String) = chooseStart(itemId) { at ->
    play(itemId, at)
    open(PlayerScreen(this, itemId))
}

/** The library uses the same position choice as the book page without opening the player. */
internal fun Shell.quickListen(itemId: String) {
    if (player.service?.let { it.book?.id == itemId && it.wantsToPlay } == true) {
        player.pause()
    } else chooseStart(itemId) { play(itemId, it) }
}

/** Read only, playback stays as it is. From an e-book with a separate audiobook the reader gets the audiobook, it holds the listening position. */
internal fun Shell.read(itemId: String) {
    val entry = lorecue.read.entryForItem(itemId) ?: return
    open(ReaderScreen(this, entry.key, entry.itemId.ifEmpty { itemId }))
}

/** Listen, and the text follows the narration. */
internal fun Shell.listenAndRead(itemId: String) = chooseStart(itemId) { at ->
    val entry = lorecue.read.entryForItem(itemId)
    play(itemId, at)
    if (entry != null) open(ReaderScreen(this, entry.key, itemId, follow = true, startAt = at))
}

private fun Shell.play(itemId: String, at: Double?) {
    player.playBook(itemId, at, if (at != null) Note.FROM_TEXT else null)
    if (at != null) lorecue.sync.request(SyncReason.SEEK)
}

/** If somebody read on without audio, listening could start at two places. The app does not guess, it asks. */
private fun Shell.chooseStart(itemId: String, go: (Double?) -> Unit) {
    val progress = lorecue.db.progress(itemId)
    val ahead = lorecue.read.readAheadFor(itemId, progress)
    if (ahead == null || player.service?.let { it.book?.id == itemId && it.wantsToPlay } == true) return go(null)
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.start_where)
        .setItems(
            arrayOf(
                context.getString(R.string.start_read, TimeText.clock(ahead)),
                context.getString(R.string.start_heard, TimeText.clock(progress?.time ?: 0.0)),
            ),
        ) { _, i -> go(if (i == 0) ahead else null) }
        .show()
}
