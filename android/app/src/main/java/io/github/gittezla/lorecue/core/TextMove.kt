package io.github.gittezla.lorecue.core

import kotlin.math.abs

/**
 * Finds a noted sentence again in another version of the same text. When the server processes a text again, the
 * sentences are counted differently, and the number alone would point to the wrong place.
 */
object TextMove {
    /** This many characters are noted from the sentence on, beyond its end: a short sentence occurs too often. */
    const val WORDS = 60

    /** A single sentence has to be at least this long to count as the same one without its neighbours. */
    private const val ALONE = 12

    /** The wording from a sentence on, empty outside the text. */
    fun words(book: ReadBook, sentence: Int): String {
        if (sentence !in book.sentences.indices) return ""
        val out = StringBuilder()
        var i = sentence
        while (i < book.sentences.size && out.length < WORDS) {
            if (i > sentence) out.append(' ')
            out.append(book.sentences[i++])
        }
        return out.take(WORDS).toString()
    }

    /**
     * The sentence in [book] that [mark] means: the same wording closest to the old number, otherwise the sentence at
     * the noted audio time, otherwise the number.
     */
    fun find(book: ReadBook, mark: ReadMark): Int {
        val last = (book.sentences.size - 1).coerceAtLeast(0)
        val words = mark.words
        if (words.isNotEmpty()) {
            if (words(book, mark.sentence) == words) return mark.sentence
            var same = -1
            var alone = -1
            for (i in book.sentences.indices) {
                val s = book.sentences[i]
                val near = { other: Int -> other < 0 || abs(i - mark.sentence) < abs(other - mark.sentence) }
                if (s.isEmpty() || !(words.startsWith(s) || s.startsWith(words))) continue
                if (near(same) && words(book, i) == words) same = i
                if (s.length >= ALONE && near(alone)) alone = i
            }
            if (same >= 0) return same
            if (alone >= 0) return alone
        }
        // If the old number is still at the same audio time it stays: the sentence was only written differently
        val same = book.timeFor(mark.sentence.coerceIn(0, last))?.let { abs(it - mark.time) < 1 } == true && mark.sentence <= last
        if (mark.time >= 0 && !same) book.nearestSentence(mark.time).takeIf { it >= 0 }?.let { return it }
        return mark.sentence.coerceIn(0, last)
    }

    /** Reading position and bookmarks with their wording from [book] where it is still missing. */
    fun worded(book: ReadBook, data: BackupBook): BackupBook {
        fun add(m: ReadMark) = if (m.words.isEmpty()) m.copy(words = words(book, m.sentence)) else m
        return data.copy(position = data.position?.let(::add), marks = data.marks.map(::add))
    }

    /** [mark] in [book], with wording and audio time from there. */
    private fun moved(book: ReadBook, mark: ReadMark): ReadMark {
        val to = find(book, mark)
        return mark.copy(sentence = to, words = words(book, to), time = if (mark.time >= 0 || book.timed) book.timeFor(to) ?: -1.0 else mark.time)
    }

    /**
     * The user's data for a text converted to a new version. [old] is the text the numbers come from, null if it is
     * gone; then only the noted wording helps.
     */
    fun moved(old: ReadBook?, new: ReadBook, data: BackupBook): BackupBook {
        val known = if (old != null) worded(old, data) else data
        return BackupBook(
            position = known.position?.let {
                // Behind the last sentence means that the book was read to the end
                if (it.sentence == (old ?: new).sentences.size) it.copy(sentence = new.sentences.size) else moved(new, it)
            },
            // Bookmarks carry no audio time; here it only helps to find them again
            marks = known.marks.map { m -> moved(new, m.copy(time = old?.timeFor(m.sentence) ?: -1.0)).copy(time = m.time) }.distinctBy { it.sentence }.sortedBy { it.sentence },
            turns = data.turns.map { t ->
                when {
                    old == null -> t
                    t.until >= old.sentences.size -> t.copy(until = new.sentences.size)
                    else -> t.copy(until = find(new, ReadMark(t.until, 0, old.timeFor(t.until) ?: -1.0, words(old, t.until))))
                }
            },
        )
    }

    /** The same for the way back after a jump. */
    fun moved(old: ReadBook?, new: ReadBook, jump: ReadJump): ReadJump {
        if (old == null || !jump.open) return jump
        fun at(s: Int) = if (s < 0) s else find(new, ReadMark(s, 0, old.timeFor(s) ?: -1.0, words(old, s)))
        return jump.copy(back = at(jump.back), limit = at(jump.limit))
    }
}
