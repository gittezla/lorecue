package io.github.gittezla.lorecue.core

/**
 * How much is left to the end of the chapter and the book: in words, and from that as time. Listeners get the
 * audio time, readers the reading time at their own pace.
 */
class ReadPace(private val book: ReadBook) {
    /** Words before each sentence, at the end the words of the whole book. */
    private val wordsBefore = IntArray(book.sentences.size + 1).also { sum ->
        for (i in book.sentences.indices) sum[i + 1] = sum[i] + words(book.sentences[i])
    }

    /** First sentence of each chapter, ascending. */
    private val chapterStarts: IntArray = book.chapters
        .filter { it.paragraph in 0 until book.paragraphs }
        .map { book.firstSentence(it.paragraph) }
        .distinct().sorted().toIntArray()

    private fun words(sentence: String): Int {
        var n = 0
        var inside = false
        for (c in sentence) {
            if (c.isWhitespace()) inside = false
            else if (!inside) {
                inside = true
                n++
            }
        }
        return n
    }

    /** Words of the sentences from [from] to before [until]. */
    fun words(from: Int, until: Int): Int {
        val a = from.coerceIn(0, book.sentences.size)
        val b = until.coerceIn(a, book.sentences.size)
        return wordsBefore[b] - wordsBefore[a]
    }

    /** The first sentence of the chapter after [sentence]; in the last chapter the number of sentences. */
    fun chapterEnd(sentence: Int): Int = chapterStarts.firstOrNull { it > sentence } ?: book.sentences.size

    /** Reading time in seconds from [from] to before [until] at [wordsPerMinute]. */
    fun readingSeconds(from: Int, until: Int, wordsPerMinute: Int): Double =
        words(from, until) * 60.0 / wordsPerMinute.coerceAtLeast(1)

    /** Audio time in seconds from the listening position [heard] to before [until] at [speed]; null without times. */
    fun listeningSeconds(heard: Double, until: Int, speed: Float = 1f): Double? {
        val end = if (until >= book.sentences.size) book.duration.takeIf { it > 0 } ?: book.timeFor(book.sentences.size - 1) else book.timeFor(until)
        return end?.let { ((it - heard) / speed.coerceAtLeast(0.1f)).coerceAtLeast(0.0) }
    }

    companion object {
        /** The new reading pace after a page of [words] words took [seconds]. Outliers do not count. */
        fun learned(old: Int, words: Int, seconds: Double): Int {
            if (words < 40 || seconds < 5 || seconds > 480) return old
            val sample = (words * 60.0 / seconds).coerceIn(80.0, 600.0)
            return (old * 0.75 + sample * 0.25).toInt()
        }

        /** "12 min" or "3 h 5 min". */
        fun left(seconds: Double): String {
            val minutes = ((seconds + 30) / 60).toLong()
            return when {
                minutes < 1 -> "<1 min"
                minutes < 60 -> "$minutes min"
                else -> "${minutes / 60} h ${minutes % 60} min"
            }
        }
    }
}
