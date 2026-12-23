package io.github.gittezla.lorecue.core

/** A character as one chapter describes them. */
data class LoreCharacter(
    val name: String,
    val aliases: List<String> = emptyList(),
    val role: String = "",
    /** false: only mentioned in this chapter. */
    val appears: Boolean = true,
    /** What happens to or through the character in this chapter. */
    val events: String = "",
    /** Who this is and how things stand for them at the end of this chapter. */
    val portrait: String = "",
)

enum class TermKind(val key: String) {
    PLACE("place"), GROUP("group"), OBJECT("object"), EVENT("event"), CONCEPT("concept");

    companion object {
        fun of(key: String): TermKind = entries.firstOrNull { it.key == key.lowercase() } ?: CONCEPT
    }
}

data class LoreTerm(val name: String, val aliases: List<String>, val kind: TermKind, val text: String)

/** "[a] is [kind] [b]", for example "Mr. Utterson", "friend of", "Dr. Jekyll". */
data class LoreRelation(val a: String, val kind: String, val b: String, val text: String)

/** The entry of one chapter. It only holds what is known at the end of that chapter. */
data class LoreChapter(
    val index: Int,
    val title: String,
    /** First sentence of the chapter. */
    val from: Int,
    /** First sentence after the chapter; 0 or less if unknown. */
    val until: Int,
    val summary: String,
    val characters: List<LoreCharacter> = emptyList(),
    val terms: List<LoreTerm> = emptyList(),
    val relations: List<LoreRelation> = emptyList(),
)

/**
 * The knowledge about a book, chapter by chapter, for example what happened so far and who is who.
 *
 * **The spoiler rule.** Everything here goes through [read]: a chapter entry is only used once the reader or
 * listener has passed its end. The position is always given as `readUntil`, the first sentence that has *not* been
 * read or heard yet; at the end of the book that is the number of sentences. There is no way to get at an entry
 * without giving a position, and names, aliases and relations are put together only from the entries allowed there.
 */
class Lore(
    val key: String,
    /** Version of the text the sentence numbers belong to. */
    val textVersion: String,
    val language: String,
    chapters: List<LoreChapter>,
    /** Number of sentences in the text. */
    private val sentences: Int,
) {
    private val all = chapters.sortedWith(compareBy({ it.from }, { it.index }))

    val isEmpty: Boolean get() = all.isEmpty()

    /** Do the sentence numbers belong to this text? If not, nothing may be shown: the limits would be wrong. */
    fun fits(text: ReadBook): Boolean = textVersion == text.version && sentences == text.sentences.size

    /** The chapters completed at this position, in reading order. */
    fun read(readUntil: Int): List<LoreChapter> = all.filter { passed(it, readUntil) }

    private fun passed(c: LoreChapter, readUntil: Int): Boolean =
        // Without a usable end the entry waits for the end of the book
        if (c.until > c.from && c.until <= sentences) readUntil >= c.until else readUntil >= sentences

    /** First sentence of the chapter that is being read, for looking up passages in it. */
    fun chapterStart(readUntil: Int): Int? = all.lastOrNull { it.from <= readUntil }?.from

    // ---- Characters ----

    /** What a chapter says about a character. */
    data class Scene(val chapter: LoreChapter, val entry: LoreCharacter)

    /** A character put together from all chapters read so far. */
    class Person(val name: String, val otherNames: List<String>, val scenes: List<Scene>) {
        val role: String = scenes.lastOrNull { it.entry.role.isNotBlank() }?.entry?.role.orEmpty()

        /** The latest portrait and the chapter it comes from. */
        val portrait: Scene? = scenes.lastOrNull { it.entry.portrait.isNotBlank() }

        val appears: Boolean = scenes.any { it.entry.appears }

        /** Chapter by chapter: what the character did or went through. */
        val story: List<Scene> = scenes.filter { it.entry.events.isNotBlank() }

        val names: List<String> get() = listOf(name) + otherNames
    }

    fun people(readUntil: Int): List<Person> =
        grouped(read(readUntil), { it.characters }, { it.name }, { it.aliases }).map { g -> Person(g.name, g.others, g.entries.map { Scene(it.first, it.second) }) }

    class Cast(
        /** Took part in one of the last completed chapters. */
        val recent: List<Person>,
        val others: List<Person>,
        /** So far only talked about. */
        val mentioned: List<Person>,
    ) {
        val isEmpty: Boolean get() = recent.isEmpty() && others.isEmpty() && mentioned.isEmpty()
    }

    /** All characters known so far, those from the latest chapters first. */
    fun cast(readUntil: Int): Cast {
        val lately = read(readUntil).filter { it.characters.isNotEmpty() }.takeLast(RECENT_CHAPTERS).toSet()
        val (seen, mentioned) = people(readUntil).partition { it.appears }
        val (recent, others) = seen.partition { p -> p.scenes.any { it.entry.appears && it.chapter in lately } }
        // Whoever fills more chapters comes first
        val order = compareByDescending<Person> { p -> p.scenes.count { it.entry.appears } }.thenBy { it.name.lowercase() }
        return Cast(recent.sortedWith(order), others.sortedWith(order), mentioned.sortedBy { it.name.lowercase() })
    }

    // ---- Places and terms ----

    /** A place, group, object, event or concept with its latest description. */
    class Topic(val name: String, val otherNames: List<String>, val kind: TermKind, val text: String, val chapter: LoreChapter) {
        val names: List<String> get() = listOf(name) + otherNames
    }

    fun topics(readUntil: Int): List<Topic> =
        grouped(read(readUntil), { it.terms }, { it.name }, { it.aliases }).map { g ->
            val (chapter, latest) = g.entries.last { it.second.text.isNotBlank() || it == g.entries.last() }
            Topic(g.name, g.others, latest.kind, latest.text, chapter)
        }.sortedBy { it.name.lowercase() }

    // ---- Relations ----

    /** A relation seen from one side. */
    class Link(
        /** The name on the other side. */
        val other: String,
        /** How the two are related, for example "friend of". */
        val kind: String,
        /** true if [kind] says what this side is to the other, false if it is the other way round. */
        val worded: Boolean,
        val text: String,
        val chapter: LoreChapter,
        /** The card on the other side, if there is one at this position. */
        val person: Person?,
        val topic: Topic?,
    )

    /** The latest state of every relation of something that goes by [names], newest first. */
    fun links(names: List<String>, readUntil: Int): List<Link> {
        val own = names.map(::plain).toSet()
        val people = people(readUntil)
        val topics = topics(readUntil)
        val latest = LinkedHashMap<String, Link>()
        for (chapter in read(readUntil)) for (r in chapter.relations) {
            val fromHere = plain(r.a) in own
            if (fromHere == (plain(r.b) in own)) continue
            val other = if (fromHere) r.b else r.a
            val person = people.firstOrNull { p -> p.names.any { plain(it) == plain(other) } }
            val topic = if (person == null) topics.firstOrNull { t -> t.names.any { plain(it) == plain(other) } } else null
            val shown = person?.name ?: topic?.name ?: other
            // Remove first, so that the order follows the latest mention
            latest.remove(plain(shown))
            latest[plain(shown)] = Link(shown, r.kind, fromHere, r.text, chapter, person, topic)
        }
        return latest.values.toList().asReversed()
    }

    // ---- Looking up a word ----

    class Found(val people: List<Person>, val topics: List<Topic>) {
        val size: Int get() = people.size + topics.size
    }

    /** Characters and terms that a tapped word can mean: the word is a name or a part of one. */
    fun find(word: String, readUntil: Int): Found {
        val w = plain(stem(word))
        if (w.length < 2 || w in FILLERS) return Found(emptyList(), emptyList())
        fun hit(names: List<String>) = names.any { name -> plain(name) == w || parts(name).any { it == w } }
        return Found(people(readUntil).filter { hit(it.names) }, topics(readUntil).filter { hit(it.names) })
    }

    // ---- Putting names together ----

    private class Group<T>(var name: String, val entries: ArrayList<Pair<LoreChapter, T>>, val names: LinkedHashMap<String, String>) {
        val others: List<String> get() = names.filterKeys { it != plain(name) }.values.toList()
    }

    /**
     * Collects the entries that mean the same thing. The name decides. If a later chapter uses a new name, the
     * entry joins an earlier one when one side lists the other as an alias, but only if that earlier name does not
     * have an entry of its own in the same chapter: two people stay two people as long as the book treats them so.
     */
    private fun <T> grouped(chapters: List<LoreChapter>, of: (LoreChapter) -> List<T>, name: (T) -> String, aliases: (T) -> List<String>): List<Group<T>> {
        val groups = ArrayList<Group<T>>()
        for (chapter in chapters) {
            val here = of(chapter)
            val ownNames = here.map { plain(name(it)) }.toSet()
            for (entry in here) {
                val n = plain(name(entry))
                if (n.isEmpty()) continue
                val also = aliases(entry).map(::plain).toSet()
                val group = groups.firstOrNull { plain(it.name) == n }
                    ?: groups.firstOrNull { g -> plain(g.name) !in ownNames && (n in g.names.keys || plain(g.name) in also) }
                    ?: Group<T>(name(entry), ArrayList(), LinkedHashMap()).also { groups += it }
                group.entries += chapter to entry
                group.name = name(entry).trim()
                (listOf(name(entry)) + aliases(entry)).forEach { if (it.isNotBlank()) group.names.putIfAbsent(plain(it), it.trim()) }
            }
        }
        return groups
    }

    companion object {
        /** So many completed chapters count as "recently". */
        const val RECENT_CHAPTERS = 2

        /** Parts of names that say nothing on their own. */
        private val FILLERS = setOf(
            "the", "a", "an", "of", "and", "in", "on", "at", "to", "for", "mr", "mrs", "ms", "miss", "dr", "sir", "lady", "lord",
            "st", "de", "la", "le", "von", "van", "der", "old", "young", "his", "her", "its", "is", "he", "she", "it",
        )

        /** For comparing names: lower case, without punctuation at the edges and with single spaces. */
        fun plain(name: String): String =
            name.replace('\u2019', '\'').lowercase().split(' ', '\u00a0', '\n').map { it.trim { c -> !c.isLetterOrDigit() } }.filter { it.isNotEmpty() }.joinToString(" ")

        private fun parts(name: String): List<String> = plain(name).split(' ', '-').map(::stem).filter { it.length > 1 && it !in FILLERS }

        /** Without an English possessive: "Utterson's" and "Jekylls'" become the name itself. */
        private fun stem(word: String): String {
            val w = word.replace('\u2019', '\'').trim { !it.isLetterOrDigit() && it != '\'' }
            return when {
                w.endsWith("'s", ignoreCase = true) -> w.dropLast(2)
                w.endsWith("'") -> w.dropLast(1)
                else -> w
            }.trim('\'')
        }

        /** The word at a character position of a text, null between words. */
        fun wordAt(text: String, offset: Int): String? {
            fun part(i: Int): Boolean {
                val c = text.getOrNull(i) ?: return false
                if (c.isLetterOrDigit()) return true
                // Hyphens and apostrophes only count inside a word
                return c in "-'\u2019" && text.getOrNull(i - 1)?.isLetterOrDigit() == true && text.getOrNull(i + 1)?.isLetterOrDigit() == true
            }
            val at = if (part(offset)) offset else if (part(offset - 1)) offset - 1 else return null
            var from = at
            var to = at
            while (part(from - 1)) from--
            while (part(to + 1)) to++
            return stem(text.substring(from, to + 1)).takeIf { it.length >= 2 }
        }

        /** Sentences from [from] to before [before] that contain [word] as a whole word, also in the possessive. */
        fun passages(text: ReadBook, word: String, from: Int, before: Int): List<Int> {
            val pattern = Regex("""(?<![\p{L}\p{N}])""" + Regex.escape(stem(word)) + """(?:['\u2019]s?)?(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
            return (from.coerceAtLeast(0) until before.coerceAtMost(text.sentences.size)).filter { pattern.containsMatchIn(text.sentences[it]) }
        }
    }
}
