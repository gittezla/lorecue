package io.github.gittezla.lorecue.core

import kotlin.math.abs

/** A chapter of the text: its title and first paragraph. */
data class ReadChapter(val title: String, val paragraph: Int)

/** A text on the Lorecue server. [itemId] is the Audiobookshelf item it belongs to. */
data class ReadEntry(
    val key: String,
    val itemId: String,
    val title: String,
    val author: String,
    /** The sentences carry audio times. */
    val timed: Boolean,
    /** Changes whenever sentence numbers could have changed. */
    val version: String,
    val sentences: Int,
    val size: Long,
    /** Number of images in the text and their total size. */
    val images: Int = 0,
    val imageBytes: Long = 0,
    /** Version of the book knowledge ([Lore]), empty if there is none. */
    val knowledge: String = "",
    /** Set if the e-book is an item of its own in Audiobookshelf. [itemId] is the audiobook then. */
    val ebookItemId: String = "",
    /** null without audio, and with a server that does not tell. */
    val readAlong: ReadAlong? = null,
    /** null with a server that does not tell. */
    val summaries: Summaries? = null,
) {
    /** The text does not follow the narration yet, but it will. */
    val followsLater: Boolean get() = !timed && readAlong?.coming == true
}

/** How far the server is with the audio times of a text. [percent] of the audiobook are done, [secondsLeft] is 0 if unknown. */
data class ReadAlong(val state: State, val percent: Int = 0, val secondsLeft: Int = 0) {
    enum class State { READY, RUNNING, WAITING, PAUSED, STOPPED, BUILDING, FAILED, OFF }

    /** It is on its way and will be ready without anybody doing something in the app. */
    val coming: Boolean get() = state in setOf(State.RUNNING, State.WAITING, State.PAUSED, State.STOPPED, State.BUILDING)
}

/** How far the summaries and characters of a book are. [message] and [job] are only there for an admin. */
data class Summaries(val state: State, val done: Int = 0, val chapters: Int = 0, val message: String = "", val job: String = "") {
    /** [PART] is a book that was started and is not worked on. [BUDGET] and [FAILED] say why that is. */
    enum class State { NONE, WAITING, RUNNING, PART, BUDGET, FAILED, COMPLETE }

    val active: Boolean get() = state == State.WAITING || state == State.RUNNING
}

/** What the signed-in user can do about missing summaries. For [SETUP] the server needs an AI provider first. */
enum class SummaryAccess { NONE, SETUP, START }

/** What the Lorecue server offers this user. */
data class ServerFeatures(val ask: Boolean = false, val summaries: SummaryAccess = SummaryAccess.NONE)

/** What it would cost to have the rest of a book read. [usd] is null if no price is known for the [model]. */
data class SummaryEstimate(
    val usd: Double?, val tokens: Long, val model: String, val provider: String, val chapters: Int, val leftOut: Int,
    /** Where the server stops by itself, because the guess can be wrong. In US dollars, or in tokens without a price. */
    val limit: Double,
)

/** An AI provider the server can use. [ready] is false as long as its key is missing. */
data class AiProvider(val id: String, val name: String, val ready: Boolean, val model: String, val askModel: String)

/** The AI of the server. [provider] is empty if none is in use. */
data class AiChoice(val provider: String, val providers: List<AiProvider>) {
    val current: AiProvider? get() = providers.firstOrNull { it.id == provider }
}

/** A model and a guess what a book would cost with it, null if no price is known. */
data class AiModel(val id: String, val usd: Double?)

/** The models of a provider. The guesses are for a usual novel ([novel]) or for a certain book. */
data class AiModels(val models: List<AiModel>, val novel: Boolean, val suggested: String)

/** An image in the text, width and height in pixels. */
data class ReadImage(val width: Int, val height: Int)

/**
 * A bookmark or reading position: a sentence and when it was noted. [time] is the audio time of the sentence, -1
 * without audio. [words] is the wording from that sentence on, which finds it again in a new version ([TextMove]).
 */
data class ReadMark(val sentence: Int, val at: Long, val time: Double = -1.0, val words: String = "")

/**
 * The text of a book in paragraphs and sentences. With an audiobook every spoken sentence carries the time it
 * starts at; sentences that are not spoken have -1. This allows both: following playback in the text and setting
 * the listening position from the text.
 */
class ReadBook(
    val key: String,
    val itemId: String,
    val title: String,
    val version: String,
    val duration: Double,
    val chapters: List<ReadChapter>,
    /** First sentence of each paragraph. */
    private val paragraphStart: IntArray,
    private val heading: BooleanArray,
    val sentences: Array<String>,
    val times: DoubleArray,
    /** Italic and bold per paragraph as triples (from, to, kind) within the paragraph's text, null without. */
    private val styles: Array<IntArray?> = arrayOfNulls(paragraphStart.size),
    /** Per paragraph the number of its image, -1 for text. An image paragraph has no sentences. */
    private val picture: IntArray = IntArray(paragraphStart.size) { -1 },
    val images: List<ReadImage> = emptyList(),
) {
    val paragraphs: Int get() = paragraphStart.size

    /** Italic and bold of a paragraph: triples (from, to, kind), kind being a combination from [ReadStyle]. */
    fun styles(paragraph: Int): IntArray? = styles[paragraph]

    /** Number of the image if the paragraph is one, otherwise -1. */
    fun image(paragraph: Int): Int = picture[paragraph]

    /** Sentences with a time, in reading order. Their times never go down. */
    private val timedSentences: IntArray = times.indices.filter { times[it] >= 0 }.toIntArray()

    val timed: Boolean get() = timedSentences.isNotEmpty()

    fun isHeading(paragraph: Int): Boolean = heading[paragraph]

    fun firstSentence(paragraph: Int): Int = paragraphStart[paragraph]

    fun sentenceCount(paragraph: Int): Int =
        (if (paragraph + 1 < paragraphStart.size) paragraphStart[paragraph + 1] else sentences.size) - paragraphStart[paragraph]

    fun paragraphOf(sentence: Int): Int {
        if (paragraphStart.isEmpty()) return 0
        var low = 0
        var high = paragraphStart.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (paragraphStart[mid] <= sentence) low = mid else high = mid - 1
        }
        return low
    }

    /** The sentence spoken at [time]; -1 before the first spoken sentence or without times. */
    fun sentenceAt(time: Double): Int {
        if (timedSentences.isEmpty() || time + 0.05 < times[timedSentences[0]]) return -1
        var low = 0
        var high = timedSentences.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (times[timedSentences[mid]] <= time + 0.05) low = mid else high = mid - 1
        }
        return timedSentences[low]
    }

    /**
     * How far the book is known at the listening position [time]: the first sentence that is not known yet. That is
     * the sentence being spoken, and the number of sentences once the audio is over. [finished] is the mark of a book
     * that was finished by hand. The server sets the same mark on its own shortly before the end, so there it says
     * nothing.
     */
    fun readUntil(time: Double, finished: Boolean = false): Int {
        val over = duration > 0 && time >= duration - ProgressState.HEARD_S
        val byHand = finished && time < duration - ProgressState.END_S
        return if (over || byHand) sentences.size else sentenceAt(time).coerceAtLeast(0)
    }

    /** Like [sentenceAt], but the first spoken sentence before it starts. -1 only without times. */
    fun nearestSentence(time: Double): Int =
        sentenceAt(time).takeIf { it >= 0 } ?: timedSentences.firstOrNull() ?: -1

    /**
     * The audio time of a sentence: its own, otherwise that of the next spoken sentence, at the end of the book
     * that of the last one. null if the text has no times.
     */
    fun timeFor(sentence: Int): Double? {
        if (timedSentences.isEmpty()) return null
        var low = 0
        var high = timedSentences.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timedSentences[mid] < sentence) low = mid + 1 else high = mid
        }
        return times[timedSentences[low.coerceAtMost(timedSentences.lastIndex)]]
    }

    /**
     * When the next spoken sentence after [sentence] starts, so how long [sentence] lasts; after the last one the
     * length of the audiobook. null if the text has no times.
     */
    fun timeAfter(sentence: Int): Double? {
        if (timedSentences.isEmpty()) return null
        var low = 0
        var high = timedSentences.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timedSentences[mid] <= sentence) low = mid + 1 else high = mid
        }
        if (low < timedSentences.size) return times[timedSentences[low]]
        val last = times[timedSentences.last()]
        return if (duration > last) duration else last + 5
    }

    fun chapterAt(paragraph: Int): ReadChapter? = chapters.lastOrNull { it.paragraph <= paragraph }

    /** Title of the chapter a sentence is in, null before the first one. */
    fun chapterTitle(sentence: Int): String? = chapterAt(paragraphOf(sentence))?.title

    /** How far into the book a sentence is, 0 to 100. */
    fun percent(sentence: Int): Int =
        if (sentences.size <= 1) 0 else (sentence.coerceIn(0, sentences.lastIndex) * 100L / (sentences.size - 1)).toInt()

    /** Sentences that contain [query], at most [limit] of them and all before sentence [before]. */
    fun find(query: String, limit: Int = 200, before: Int = sentences.size): List<Int> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val hits = ArrayList<Int>()
        for (i in 0 until before.coerceAtMost(sentences.size)) {
            if (sentences[i].contains(q, ignoreCase = true)) {
                hits += i
                if (hits.size >= limit) break
            }
        }
        return hits
    }
}

/** Kinds of emphasis in [ReadBook.styles]. */
object ReadStyle {
    const val ITALIC = 1
    const val BOLD = 2
}

/** Which position of a book counts: where it was last read or where it was last heard. */
object ReadState {
    /** From this distance in seconds on, reading and listening position count as different. */
    const val APART_S = 30.0

    /**
     * The reading position counts if it was read after the last listening and lies somewhere else. Then this returns
     * its audio time, otherwise null.
     */
    fun readAhead(text: ReadBook, mark: ReadMark?, progress: LocalProgress?): Double? =
        readAhead(mark?.copy(time = text.timeFor(mark.sentence) ?: -1.0), progress)

    /** The same without the text, using the audio time noted with the reading position. */
    fun readAhead(mark: ReadMark?, progress: LocalProgress?): Double? {
        if (mark == null || mark.time < 0) return null
        if (progress != null && mark.at <= progress.updatedAt) return null
        return if (abs(mark.time - (progress?.time ?: 0.0)) > APART_S) mark.time else null
    }

    /**
     * How far the book is known from reading: the first sentence that is not read yet. Once the last page is left, the
     * reader stores the number of sentences, one more than the last sentence has.
     */
    fun readUntil(text: ReadBook, mark: ReadMark?, jump: ReadJump = ReadJump.NONE): Int =
        jump.known((mark?.sentence ?: 0).coerceIn(0, text.sentences.size))

    /** How far the book is known when it is neither open nor playing: whichever was used last counts, reading or listening. */
    fun known(text: ReadBook, mark: ReadMark?, jump: ReadJump, progress: LocalProgress?): Int {
        val heard = if (text.timed && progress != null) text.readUntil(progress.time, progress.finished) else null
        return if (heard == null || (mark != null && mark.at > progress!!.updatedAt)) readUntil(text, mark, jump) else heard
    }
}
