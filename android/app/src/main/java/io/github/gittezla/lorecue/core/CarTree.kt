package io.github.gittezla.lorecue.core

/**
 * What a car (Android Auto) sees of the library: four tabs and the lists below them.
 *
 * Plain Kotlin without Android classes, so structure and search can be tested. The playback service turns the
 * [Node]s into Media3 items and resolves the chosen id with [play].
 */
class CarTree(private val text: Labels) {
    /** The texts from the string resources. */
    class Labels(
        val app: String,
        val continueListening: String,
        val chapters: String,
        val downloaded: String,
        val library: String,
        val all: String,
        val series: String,
        val authors: String,
        val finished: String,
        val youAreHere: String,
        val left: (String) -> String,
        val books: (Int) -> String,
        val chapter: (Int) -> String,
    )

    data class Node(
        val id: String,
        val title: String,
        val subtitle: String = "",
        /** Playable (book, chapter) or a folder to browse. */
        val playable: Boolean = false,
        /** The book whose cover belongs to the entry. */
        val coverOf: String? = null,
        /** Share heard from 0 to 1, only for books. */
        val progress: Double? = null,
    )

    /** A snapshot of the data the lists are built from. */
    class Data(
        val books: List<Book>,
        val progress: Map<String, LocalProgress>,
        /** Books that are completely on the phone. */
        val downloaded: Set<String>,
        /** The loaded or last heard book with its chapters. */
        val current: Book?,
        /** Books the user took out of "Continue", and when. */
        val setAside: Map<String, Long> = emptyMap(),
    )

    /** An entry chosen for playback: a book, with [chapter] from the start of that chapter. */
    data class Play(val bookId: String, val chapter: Int?)

    /** A folder or tab itself, for when the car asks about a single entry. */
    fun folder(id: String, data: Data): Node? = when {
        id == ROOT -> Node(ROOT, text.app)
        id == CONTINUE -> Node(CONTINUE, text.continueListening)
        id == CHAPTERS -> Node(CHAPTERS, text.chapters, data.current?.title.orEmpty())
        id == DOWNLOADED -> Node(DOWNLOADED, text.downloaded)
        id == LIBRARY -> Node(LIBRARY, text.library)
        id == ALL -> Node(ALL, text.all, text.books(audio(data).size))
        id == SERIES -> Node(SERIES, text.series)
        id == AUTHORS -> Node(AUTHORS, text.authors)
        id.startsWith(ONE_SERIES) -> Node(id, id.removePrefix(ONE_SERIES))
        id.startsWith(ONE_AUTHOR) -> Node(id, id.removePrefix(ONE_AUTHOR))
        else -> null
    }

    /** The content of a folder. null means there is no such id. */
    fun children(parentId: String, data: Data): List<Node>? = when {
        parentId == ROOT -> listOf(CONTINUE, CHAPTERS, DOWNLOADED, LIBRARY).mapNotNull { folder(it, data) }
        parentId == CONTINUE -> continueBooks(data).map { book(it, data, remaining = true) }
        parentId == CHAPTERS -> chapters(data)
        parentId == DOWNLOADED -> byTitle(audio(data).filter { it.id in data.downloaded }).map { book(it, data) }
        parentId == LIBRARY -> listOf(ALL, SERIES, AUTHORS).mapNotNull { folder(it, data) }
        parentId == ALL -> byTitle(audio(data)).map { book(it, data) }
        parentId == SERIES -> groups(audio(data).mapNotNull { seriesOf(it)?.first }, ONE_SERIES)
        parentId == AUTHORS -> groups(audio(data).map { it.author }.filter { it.isNotBlank() }, ONE_AUTHOR)
        parentId.startsWith(ONE_SERIES) -> {
            val name = parentId.removePrefix(ONE_SERIES)
            audio(data).filter { seriesOf(it)?.first == name }
                .sortedWith(compareBy({ seriesOf(it)?.second ?: Double.MAX_VALUE }, { it.title.lowercase() }))
                .map { book(it, data) }
        }
        parentId.startsWith(ONE_AUTHOR) -> {
            val name = parentId.removePrefix(ONE_AUTHOR)
            audio(data).filter { it.author == name }
                .sortedWith(compareBy({ seriesOf(it)?.first?.lowercase().orEmpty() }, { seriesOf(it)?.second ?: Double.MAX_VALUE }, { it.title.lowercase() }))
                .map { book(it, data) }
        }
        else -> null
    }

    fun book(b: Book, data: Data, remaining: Boolean = false): Node {
        val p = data.progress[b.id]
        val duration = if (b.duration > 0) b.duration else (p?.duration ?: 0.0)
        val finished = ProgressState.finished(b, p)
        val time = if (p != null && ProgressState.inProgress(b, p) && duration > 0) p.time else null
        val state = when {
            finished -> text.finished
            time == null -> ""
            remaining -> text.left(TimeText.span(duration - time))
            else -> "${(time * 100 / duration).toInt()} %"
        }
        val fraction = when {
            finished -> 1.0
            time != null -> (time / duration).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        return Node(b.id, b.title, listOf(b.author, state).filter { it.isNotBlank() }.joinToString(" · "), playable = true, coverOf = b.id, progress = fraction)
    }

    private fun chapters(data: Data): List<Node> {
        val b = data.current ?: return emptyList()
        val at = data.progress[b.id]?.time ?: 0.0
        val now = BookTimeline.chapterAt(b.chapters, at)
        return b.chapters.mapIndexed { i, c ->
            val title = c.title.ifBlank { text.chapter(i + 1) }
            val time = TimeText.clock(c.start) + if (c === now) " · ${text.youAreHere}" else ""
            Node(chapterId(b.id, i), title, time, playable = true, coverOf = b.id)
        }
    }

    /** A folder per name with its number of books, in alphabetical order regardless of case. */
    private fun groups(names: List<String>, prefix: String): List<Node> =
        names.groupingBy { it }.eachCount().entries
            .sortedWith(compareBy<Map.Entry<String, Int>, String>(String.CASE_INSENSITIVE_ORDER) { it.key }.thenBy { it.key })
            .map { (name, n) -> Node(prefix + name, name, text.books(n)) }

    companion object {
        const val ROOT = "lorecue:root"
        const val CONTINUE = "lorecue:continue"
        const val CHAPTERS = "lorecue:chapters"
        const val DOWNLOADED = "lorecue:downloaded"
        const val LIBRARY = "lorecue:library"
        const val ALL = "lorecue:all"
        const val SERIES = "lorecue:all-series"
        const val AUTHORS = "lorecue:all-authors"
        private const val ONE_SERIES = "lorecue:series:"
        private const val ONE_AUTHOR = "lorecue:author:"
        private const val CHAPTER = "/chapter/"

        /** "Continue" in the car never shows more books than this. */
        const val CONTINUE_MAX = 12

        fun chapterId(bookId: String, index: Int) = "$bookId$CHAPTER$index"

        /** Resolves the id of a playable entry. Folders and empty ids give null. */
        fun play(mediaId: String): Play? {
            if (mediaId.isEmpty() || mediaId.startsWith("lorecue:")) return null
            val bookId = mediaId.substringBefore('/')
            if (bookId.isEmpty()) return null
            val chapter = mediaId.substringAfter(CHAPTER, "").toIntOrNull()?.takeIf { it >= 0 }
            return Play(bookId, chapter)
        }

        /** Only books with audio can be played in a car. */
        private fun audio(data: Data) = data.books.filter { it.hasAudio }

        /** Started books, the last heard one first. */
        fun continueBooks(data: Data): List<Book> =
            audio(data).filter { ProgressState.inProgress(it, data.progress[it.id]) && !SetAside.hides(data.setAside, it.id, data.progress[it.id]?.updatedAt ?: 0L) }
                .sortedByDescending { data.progress[it.id]?.updatedAt ?: 0L }
                .take(CONTINUE_MAX)

        private val separators = Regex("""[^\p{L}\p{N}]+""")

        /**
         * Search for the car and voice control ("Play ... on Lorecue"). Matches with all words come first, and the
         * title counts more than author and series.
         */
        fun search(books: List<Book>, query: String): List<Book> {
            val words = query.lowercase().split(separators).filter { it.isNotEmpty() }
            if (words.isEmpty()) return emptyList()
            fun score(b: Book): Int {
                val title = b.title.lowercase()
                val rest = "${b.author} ${b.series}".lowercase()
                val inTitle = words.count { it in title }
                val inRest = words.count { it !in title && it in rest }
                if (inTitle + inRest == 0) return 0
                var score = inTitle * 10 + inRest * 4
                if (inTitle + inRest == words.size) score += 100
                if (inTitle == words.size && title.split(separators).filter { it.isNotEmpty() } == words) score += 50
                return score
            }
            return books.filter { it.hasAudio }.map { it to score(it) }.filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<Book, Int>> { it.second }.thenBy { it.first.title.lowercase() })
                .map { it.first }
        }

        private val numbered = Regex("""^(.*?)\s+#(\d+(?:\.\d+)?)$""")

        /**
         * Name and number of a book's series. Audiobookshelf gives "Name #3", several series are separated by a
         * comma; the first one counts here.
         */
        fun seriesOf(b: Book): Pair<String, Double?>? {
            val first = b.series.split(", ").firstOrNull()?.trim().orEmpty()
            if (first.isEmpty()) return null
            val match = numbered.find(first) ?: return first to null
            val name = match.groupValues[1].trim()
            return if (name.isEmpty()) first to null else name to match.groupValues[2].toDoubleOrNull()
        }

        private fun byTitle(books: List<Book>) = books.sortedBy { it.title.lowercase() }
    }
}
