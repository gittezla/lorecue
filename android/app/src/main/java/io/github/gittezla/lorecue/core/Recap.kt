package io.github.gittezla.lorecue.core

/**
 * "Where was I?" after a break: the last completed chapter and the sentences right before the position. The spoiler
 * limit applies to both, nothing after the position is ever shown.
 */
object Recap {
    /** After a break this long the app offers it by itself. */
    const val PAUSE_MS = 3 * 24 * 60 * 60_000L

    /** This many sentences before the position are quoted. */
    const val SENTENCES = 6

    /**
     * Is the offer due? [usedAt] is when the book was last heard or read (0 = never), [closedAt] when the offer was
     * last dismissed. Both start a new period.
     */
    fun due(usedAt: Long, closedAt: Long, now: Long): Boolean = usedAt > 0 && now - maxOf(usedAt, closedAt) >= PAUSE_MS

    /** The last chapter with a summary completed at this position, null without. */
    fun chapter(lore: Lore?, readUntil: Int): LoreChapter? = lore?.read(readUntil)?.lastOrNull { it.summary.isNotBlank() }

    /** The last [count] sentences before [readUntil], one text per paragraph. Headings do not count. */
    fun passage(text: ReadBook, readUntil: Int, count: Int = SENTENCES): List<String> {
        val found = ArrayList<Int>()
        var i = readUntil.coerceAtMost(text.sentences.size) - 1
        while (i >= 0 && found.size < count) {
            if (!text.isHeading(text.paragraphOf(i))) found += i
            i--
        }
        return found.sorted().groupBy { text.paragraphOf(it) }.values.map { part -> part.joinToString(" ") { text.sentences[it] } }
    }
}
