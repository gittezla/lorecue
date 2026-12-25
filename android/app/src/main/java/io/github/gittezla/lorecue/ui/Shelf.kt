package io.github.gittezla.lorecue.ui

import android.content.Context
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.BookTimeline
import io.github.gittezla.lorecue.core.LocalProgress
import io.github.gittezla.lorecue.core.ProgressState
import io.github.gittezla.lorecue.core.ReadEntry
import io.github.gittezla.lorecue.core.ReadMark
import io.github.gittezla.lorecue.core.SetAside
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.core.SyncEvent
import io.github.gittezla.lorecue.sync.SyncRunner

/** A book in the library with how far the user is, by listening or by reading. */
internal class ShelfBook(
    val book: Book,
    /** From 0 to 1. */
    val fraction: Float,
    val finished: Boolean,
    /** When it was last heard or read, 0 = never. */
    val usedAt: Long,
    val onPhone: Boolean = false,
    // A separate reading position must never become an audio seek.
    val readingOnly: Boolean = false,
    val hasText: Boolean = readingOnly,
    val textItem: String = "",
) {
    val resumeText get() = !book.hasAudio || readingOnly
    val started: Boolean get() = fraction > 0f && !finished

    companion object {
        /** Prefer the audio position once listening has started. Otherwise show an unfinished text. */
        fun of(book: Book, progress: LocalProgress?, entry: ReadEntry?, mark: ReadMark?, onPhone: Boolean = false): ShelfBook {
            if (book.hasAudio) {
                val finished = ProgressState.finished(book, progress)
                val fraction = if (ProgressState.inProgress(book, progress)) (progress!!.time / book.duration).toFloat().coerceIn(0.001f, 1f) else 0f
                val count = entry?.sentences ?: 0
                if (!finished && fraction == 0f && mark != null && mark.sentence in 1 until (count - 1) &&
                    mark.at > (progress?.updatedAt ?: 0L)
                ) {
                    return ShelfBook(book, mark.sentence.toFloat() / (count - 1), false, mark.at, onPhone, readingOnly = true, textItem = entry?.ebookItemId.orEmpty())
                }
                return ShelfBook(book, if (finished) 1f else fraction, finished, maxOf(progress?.updatedAt ?: 0, mark?.at ?: 0), onPhone, hasText = entry != null)
            }
            val all = entry?.sentences ?: 0
            val at = mark?.sentence ?: 0
            val finished = all > 1 && at >= all - 1
            return ShelfBook(book, if (all > 1 && at > 0) (at.toFloat() / (all - 1)).coerceIn(0.001f, 1f) else 0f, finished, mark?.at ?: 0, onPhone)
        }
    }
}

internal enum class ShelfFilter(val key: String, val label: Int) {
    ALL("all", R.string.filter_all), AUDIO("audio", R.string.filter_audiobooks), EBOOK("ebook", R.string.filter_ebooks), PHONE("phone", R.string.filter_on_phone);

    fun accepts(b: ShelfBook): Boolean = when (this) {
        ALL -> true
        AUDIO -> b.book.hasAudio
        EBOOK -> b.book.ebook || b.hasText
        PHONE -> b.onPhone
    }

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: ALL
    }
}

internal enum class ShelfSort(val key: String, val label: Int) {
    TITLE("title", R.string.sort_title), AUTHOR("author", R.string.sort_author), RECENT("recent", R.string.sort_recent), ADDED("added", R.string.sort_added);

    fun sort(books: List<ShelfBook>): List<ShelfBook> {
        val byTitle = compareBy<ShelfBook> { it.book.title.lowercase() }
        return when (this) {
            TITLE -> books.sortedWith(byTitle)
            AUTHOR -> books.sortedWith(compareBy<ShelfBook>({ it.book.author.lowercase() }, { it.book.series.lowercase() }).then(byTitle))
            RECENT -> books.sortedWith(compareByDescending<ShelfBook> { it.usedAt }.then(byTitle))
            ADDED -> books.sortedWith(compareByDescending<ShelfBook> { it.book.addedAt }.then(byTitle))
        }
    }

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: TITLE
    }
}

internal object Shelf {
    /** So many started books are listed under "Continue". */
    const val CONTINUE_MAX = 3

    fun search(books: List<ShelfBook>, query: String): List<ShelfBook> {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        return books.filter { b -> "${b.book.title} ${b.book.author} ${b.book.narrator} ${b.book.series}".lowercase().let { text -> words.all { it in text } } }
    }

    fun started(books: List<ShelfBook>, aside: Map<String, Long> = emptyMap()): List<ShelfBook> {
        // A linked EPUB can have a separate cover in this library.
        val started = books.filter { it.started }
        val textIds = started.filterNot { it.book.hasAudio }.mapTo(HashSet()) { it.book.id }
        return started.filterNot { it.readingOnly && it.textItem in textIds || SetAside.hides(aside, it.book.id, it.usedAt) }
            .sortedByDescending { it.usedAt }.take(CONTINUE_MAX)
    }

    /** All books of the library with their progress. Blocks. */
    fun load(lorecue: Lorecue): List<ShelfBook> {
        val progress = lorecue.db.allProgress().associateBy { it.itemId }
        // Only what is complete plays without a connection
        val files = lorecue.downloads.completeIds()
        return lorecue.db.books(lorecue.prefs.libraryId).map { b ->
            val entry = lorecue.read.entryForItem(b.id)
            val onPhone = b.id in files || (!b.hasAudio && entry != null && lorecue.read.cached(entry.key))
            ShelfBook.of(b, progress[b.id], entry, entry?.let { lorecue.read.position(it.key) }, onPhone)
        }
    }

    /** "Chapter 5 · 2 h 10 min left" or "48% read". */
    fun where(context: Context, lorecue: Lorecue, b: ShelfBook): String {
        if (b.resumeText) return context.getString(R.string.percent_read, (b.fraction * 100).toInt())
        val time = lorecue.db.progress(b.book.id)?.time ?: 0.0
        val chapter = BookTimeline.chapterAt(lorecue.db.book(b.book.id)?.chapters.orEmpty(), time)?.title
        val left = context.getString(R.string.time_left, TimeText.span((b.book.duration - time).coerceAtLeast(0.0))).replace(' ', '\u00a0')
        return listOfNotNull(chapter, left).joinToString(SEPARATOR)
    }
}

/** The state of the sync in one sentence. */
internal fun Context.syncText(lorecue: Lorecue): String {
    val s = lorecue.sync.status
    val open = s.pending > 0
    return when (s.state) {
        SyncRunner.State.NEVER -> getString(if (open) R.string.sync_pending else R.string.sync_never)
        SyncRunner.State.RUNNING -> getString(R.string.sync_running)
        SyncRunner.State.OK if lorecue.sync.notices.any { it is SyncEvent.Conflict } -> getString(R.string.sync_question)
        SyncRunner.State.OK -> getString(R.string.sync_ok, dayTime(s.lastOkAt))
        SyncRunner.State.WAITING -> getString(if (open) R.string.sync_waiting_open else R.string.sync_waiting)
        SyncRunner.State.LOGIN -> getString(R.string.sync_login)
        SyncRunner.State.PARTIAL -> getString(R.string.sync_partial)
    }
}
