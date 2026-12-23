package io.github.gittezla.lorecue.ui

import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.core.Lore
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.core.ReadState

/**
 * How far somebody is in a book right now. Every page with book knowledge asks this again when it shows something,
 * so nothing is based on an old position.
 */
internal interface Reach {
    /** The first sentence that is not known yet, the number of sentences at the end of the book. */
    fun until(text: ReadBook): Int
}

/** The position from the phone's own records: whichever was used last, listening or reading. */
internal class StoredReach(private val lorecue: Lorecue, private val key: String, private val itemId: String) : Reach {
    override fun until(text: ReadBook): Int = ReadState.known(text, lorecue.read.position(key), lorecue.read.jump(key), lorecue.db.progress(itemId))
}

/** The listening position, live from the player. */
internal class HeardReach(private val position: () -> Double) : Reach {
    override fun until(text: ReadBook): Int = if (text.timed) text.readUntil(position()) else 0
}

/** Text and knowledge of a book together with the position. [lore] is null if there is no knowledge that fits the text. */
internal class Knowledge(private val lorecue: Lorecue, val key: String, val title: String, val text: ReadBook, val lore: Lore?, private val reach: Reach) {
    /** The user lifted the limit for this book, see [io.github.gittezla.lorecue.data.ReadStore.showsAll]. */
    val all: Boolean get() = lorecue.read.showsAll(key)

    /** Where the user is in the book. */
    val position: Int get() = reach.until(text)

    /** Up to where something may be shown. That is the position, unless the user wants to see all. */
    val until: Int get() = if (all) text.sentences.size else position

    companion object {
        /** Blocks. null if the text is neither on the phone nor on a server that can be reached. */
        fun load(lorecue: Lorecue, key: String, title: String, reach: Reach): Knowledge? {
            val text = lorecue.read.loadLocal(key)?.takeIf { lorecue.read.current(key) } ?: lorecue.read.load(key) ?: return null
            return Knowledge(lorecue, key, title, text, lorecue.read.lore(key)?.takeIf { it.fits(text) }, reach)
        }
    }
}
