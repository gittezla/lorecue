package io.github.gittezla.lorecue.core

/**
 * An answered question. [until] is how much of the book was known when it was asked, the number of sentences. The answer
 * may contain all of that, so it is only shown where at least as much is known. [chapter] is the one the server named.
 * [words] is the wording at [until], so that the limit is still right in another version of the text ([TextMove]). Empty if
 * it is not known.
 */
data class ChatTurn(val question: String, val answer: String, val until: Int, val chapter: String, val at: Long, val words: String = "")

/** What the user created for a text: reading position, bookmarks and the questions asked. */
data class BackupBook(val position: ReadMark? = null, val marks: List<ReadMark> = emptyList(), val turns: List<ChatTurn> = emptyList()) {
    val empty: Boolean get() = position == null && marks.isEmpty() && turns.isEmpty()
}

/**
 * The content of a backup on the Lorecue server: the user's own reading data for each text. Sign-in, listening
 * positions (Audiobookshelf has those), texts and downloads are not part of it.
 */
data class Backup(val books: Map<String, BackupBook>) {
    /** Without positions, bookmarks and questions. Such a state never goes to the server. */
    val empty: Boolean get() = books.values.all { it.empty }

    val positions: Int get() = books.values.count { it.position != null }
    val bookmarks: Int get() = books.values.sumOf { it.marks.size }
    val questions: Int get() = books.values.sumOf { it.turns.size }
}

/** When to back up and how a backup comes back. Knows neither network nor storage. */
object BackupRules {
    /** The shortest gap between automatic backups, shorter when leaving the reader. */
    const val GAP_MS = 10 * 60_000L
    const val LEAVE_GAP_MS = 60_000L

    enum class Step {
        /** It is still open whether the server holds a backup that is missing here: look first, upload nothing. */
        LOOK,
        SEND,
        NOTHING,
    }

    /**
     * What to do now. [answered] means that no backup is waiting for an answer (there was none, it had nothing new,
     * or the user decided). Nothing is uploaded before that, so an empty app never replaces a good backup.
     */
    fun next(answered: Boolean, here: Backup, changed: Boolean): Step = when {
        !answered -> Step.LOOK
        here.empty || !changed -> Step.NOTHING
        else -> Step.SEND
    }

    /** Has enough time passed since the last one? A clock that was set back does not hold anything up. */
    fun rested(lastAt: Long, now: Long, gapMs: Long): Boolean = now - lastAt !in 0 until gapMs

    /** Does the backup bring positions, bookmarks or questions that are missing here? */
    fun adds(here: Backup, saved: Backup): Boolean = saved.books.any { (key, theirs) ->
        val mine = here.books[key] ?: BackupBook()
        val both = merge(mine, theirs)
        both.position != mine.position || both.marks.size > mine.marks.size || both.turns.size > mine.turns.size
    }

    /** Restoring adds and never deletes: bookmarks and questions of both sides, and the later reading position. */
    fun merge(here: Backup, saved: Backup): Backup =
        Backup((here.books.keys + saved.books.keys).associateWith { merge(here.books[it] ?: BackupBook(), saved.books[it] ?: BackupBook()) })

    fun merge(mine: BackupBook, theirs: BackupBook): BackupBook = BackupBook(
        position = newer(mine.position, theirs.position),
        marks = (mine.marks + theirs.marks).distinctBy { it.sentence }.sortedBy { it.sentence },
        turns = (mine.turns + theirs.turns).distinctBy { it.at to it.question }.sortedBy { it.at },
    )

    /** The position noted later; without a time on either side the existing one stays. */
    private fun newer(mine: ReadMark?, theirs: ReadMark?): ReadMark? = when {
        mine == null -> theirs
        theirs == null || mine.at <= 0 || theirs.at <= mine.at -> mine
        else -> theirs
    }
}
