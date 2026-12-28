package io.github.gittezla.lorecue.core

/**
 * The way back after a jump in the text, and the limit up to which book knowledge and questions reach. Both hold
 * until reading really went on after the jump ([TURNS] pages) or the position was chosen on purpose. They are
 * stored with the reading position, so closing the reader does not lift the limit.
 */
data class ReadJump(
    /** The position before the last jump, where "Back" leads; -1 without. */
    val back: Int = -1,
    /** The earliest position before all jumps since: nothing beyond it has been read. -1 without. */
    val limit: Int = -1,
    val turns: Int = 0,
    /** The wording at both places, only while the text is being replaced by another version ([TextMove]). */
    val backWords: String = "",
    val limitWords: String = "",
) {
    val open: Boolean get() = back >= 0

    /** Jumped while [from] was shown. A second jump does not lift the limit of the first. */
    fun jumped(from: Int) = ReadJump(from, if (open) minOf(limit, from) else from)

    /** Turned one page. */
    fun turned(): ReadJump = if (!open || turns >= TURNS) NONE else copy(turns = turns + 1)

    /** Up to which sentence the book counts as known while [shown] is on screen. */
    fun known(shown: Int): Int = if (hides(shown)) limit else shown

    /** Is [shown] beyond what has been read? */
    fun hides(shown: Int): Boolean = open && limit in 0 until shown

    companion object {
        /** For this many pages after a jump the way back stays on offer. */
        const val TURNS = 3
        val NONE = ReadJump()
    }
}
