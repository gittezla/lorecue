package io.github.gittezla.lorecue.core

/** One audio file of an audiobook. [startOffset] is where it begins within the whole book, in seconds. */
data class Track(
    val index: Int,
    val ino: String,
    val startOffset: Double,
    val duration: Double,
    val mimeType: String,
    val ext: String,
    val size: Long,
)

data class Chapter(val start: Double, val end: Double, val title: String)

/** An Audiobookshelf item: an audiobook, an e-book, or both in one. */
data class Book(
    val id: String,
    val libraryId: String,
    val title: String,
    val author: String,
    val narrator: String,
    val series: String,
    /** Length of the audio in seconds, 0 for an e-book without audio. */
    val duration: Double,
    val addedAt: Long,
    val tracks: List<Track> = emptyList(),
    val chapters: List<Chapter> = emptyList(),
    /** When the server last changed the item (`updatedAt`). Once it changes, stored tracks and chapters are out of date. */
    val changedAt: Long = 0,
    /** The item comes with an e-book file. */
    val ebook: Boolean = false,
) {
    val hasDetail get() = tracks.isNotEmpty()
    val hasAudio get() = duration > 0
}

/**
 * Where a book stands on this phone.
 *
 * [dirty] means that the position changed here (by listening or seeking) since the last state shared with
 * the server ([baseTime], [baseLastUpdate]). [version] counts every such change, so a sync can tell when
 * listening went on in the meantime.
 */
data class LocalProgress(
    val itemId: String,
    val time: Double = 0.0,
    val duration: Double = 0.0,
    val updatedAt: Long = 0,
    val dirty: Boolean = false,
    val version: Long = 0,
    val baseTime: Double? = null,
    val baseLastUpdate: Long? = null,
    val finished: Boolean = false,
) {
    val hasBase get() = baseLastUpdate != null
}

/** When a book counts as started or finished. The library, the car and the mini player all use this. */
object ProgressState {
    /** A book counts as finished this many seconds before its end, as it does on the server. */
    const val END_S = 10.0

    /** The ending may still be spoken in those last seconds. Only this close to the end has everything been heard. */
    const val HEARD_S = 1.0

    fun finished(b: Book?, p: LocalProgress?): Boolean {
        if (p == null) return false
        val duration = if (b != null && b.duration > 0) b.duration else p.duration
        return p.finished || (duration > 0 && p.time >= duration - END_S)
    }

    /** Started and not finished yet: belongs under "Continue". */
    fun inProgress(b: Book, p: LocalProgress?): Boolean = p != null && p.time > 5 && !finished(b, p)
}

/** Books the user took out of "Continue". Their position stays, and they are back as soon as somebody goes on with them. */
object SetAside {
    /** [aside] holds since when a book is out of the list, [usedAt] is when it was last heard or read. */
    fun hides(aside: Map<String, Long>, itemId: String, usedAt: Long): Boolean = aside[itemId]?.let { usedAt <= it } == true
}

/** Where a book stands in Audiobookshelf (`/api/me/progress`). */
data class ServerProgress(
    val time: Double,
    val duration: Double,
    val lastUpdate: Long,
    val finished: Boolean,
)

/**
 * Phone and server moved on independently, and only the user can say which position counts. Kept until then.
 * [phoneTime] is where the phone was when that was noticed, [server] is what the server had.
 */
data class Conflict(val itemId: String, val phoneTime: Double, val server: ServerProgress)

/** A listening session for the server's statistics (`/api/session/local`). */
data class ListenSession(
    val id: String,
    val itemId: String,
    val startedAt: Long,
    val updatedAt: Long,
    /** Time spent listening in seconds, by the clock and not by the book. */
    val listened: Double,
    val startTime: Double,
    val time: Double,
    val closed: Boolean = false,
    /** [updatedAt] at the last successful upload, 0 = never sent. */
    val sentUpdatedAt: Long = 0,
)

/** Why a position is in the history. Stored by [key]; the screens translate it. */
enum class Note(val key: String) {
    PAUSED("paused"),
    SEEK("seek"),
    CHAPTER("chapter"),
    FROM_TEXT("from_text"),
    FROM_HISTORY("from_history"),
    FROM_SERVER("from_server"),
    PHONE_POSITION("phone_position"),
    SERVER_POSITION("server_position"),
    UNDO("undo"),
    MARKED_FINISHED("marked_finished"),
    RESTARTED("restarted");

    companion object {
        fun of(key: String): Note = entries.firstOrNull { it.key == key } ?: SEEK
    }
}

data class HistoryEntry(
    val id: Long,
    val itemId: String,
    val at: Long,
    val time: Double,
    val fromTime: Double?,
    val note: Note,
)

/** Splits a position in the book into a file and a position in that file, and back. */
object BookTimeline {
    data class Spot(val index: Int, val positionMs: Long)

    fun locate(tracks: List<Track>, time: Double): Spot {
        if (tracks.isEmpty()) return Spot(0, 0)
        val t = time.coerceAtLeast(0.0)
        for ((i, track) in tracks.withIndex()) {
            val end = track.startOffset + track.duration
            if (t < end || i == tracks.lastIndex) {
                val inTrack = (t - track.startOffset).coerceIn(0.0, track.duration)
                return Spot(i, (inTrack * 1000).toLong())
            }
        }
        return Spot(tracks.lastIndex, 0)
    }

    fun global(tracks: List<Track>, index: Int, positionMs: Long): Double {
        val track = tracks.getOrNull(index) ?: return 0.0
        return track.startOffset + positionMs.coerceAtLeast(0) / 1000.0
    }

    fun chapterAt(chapters: List<Chapter>, time: Double): Chapter? =
        chapters.lastOrNull { time >= it.start - 0.001 }
}

object TimeText {
    /** 9327.2 becomes "2:35:27", under an hour "35:27". */
    fun clock(seconds: Double): String {
        val s = seconds.coerceAtLeast(0.0).toLong()
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** Rough length for lists: "7 h 12 min". */
    fun span(seconds: Double): String {
        val s = seconds.coerceAtLeast(0.0).toLong()
        val h = s / 3600
        val m = (s % 3600) / 60
        return when {
            h > 0 && m > 0 -> "$h h $m min"
            h > 0 -> "$h h"
            m > 0 -> "$m min"
            else -> "$s s"
        }
    }
}
