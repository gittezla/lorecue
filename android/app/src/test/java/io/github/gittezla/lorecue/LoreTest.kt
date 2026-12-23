package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.Texts.head
import io.github.gittezla.lorecue.Texts.para
import io.github.gittezla.lorecue.core.Lore
import io.github.gittezla.lorecue.core.LoreChapter
import io.github.gittezla.lorecue.core.LoreCharacter
import io.github.gittezla.lorecue.core.LoreRelation
import io.github.gittezla.lorecue.core.LoreTerm
import io.github.gittezla.lorecue.core.Recap
import io.github.gittezla.lorecue.core.TermKind
import io.github.gittezla.lorecue.data.ReadJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The knowledge about a book. Above all, nothing of a chapter may be seen before its end has been passed. */
class LoreTest {
    // ---- The spoiler rule ----

    /** Five chapters of ten sentences. Every word of chapter 3 carries "#3", so a leak shows where it came from. */
    private val marked = Texts.lore(50, *(0 until 5).map { i ->
        LoreChapter(
            i, "Title #$i", i * 10, i * 10 + 10, "Summary #$i",
            characters = listOf(
                LoreCharacter("Hyde", listOf("Alias #$i"), "Role #$i", true, "Events #$i", "Portrait #$i"),
                LoreCharacter("Person #$i", emptyList(), "Role #$i", i % 2 == 0, "Events #$i", "Portrait #$i"),
            ),
            terms = listOf(LoreTerm("Soho", listOf("Quarter #$i"), TermKind.PLACE, "Text #$i"), LoreTerm("Thing #$i", emptyList(), TermKind.OBJECT, "Text #$i")),
            relations = listOf(LoreRelation("Hyde", "kind #$i", "Person #$i", "Relation #$i"), LoreRelation("Hyde", "kind #$i", "Soho", "Relation #$i")),
        )
    }.toTypedArray())

    /** Everything the app can get out of the knowledge at a position. */
    private fun everything(lore: Lore, at: Int): String = buildString {
        fun chapter(c: LoreChapter) = append(c.title).append(c.summary)
        fun person(p: Lore.Person) {
            append(p.names).append(p.role).append(p.portrait?.entry).append(p.scenes.map { it.entry }).append(p.story.map { it.entry })
            p.scenes.forEach { chapter(it.chapter) }
        }
        fun topic(t: Lore.Topic) {
            append(t.names).append(t.text)
            chapter(t.chapter)
        }
        lore.read(at).forEach(::chapter)
        lore.people(at).forEach(::person)
        lore.cast(at).let { c -> (c.recent + c.others + c.mentioned).forEach(::person) }
        lore.topics(at).forEach(::topic)
        for (names in listOf(listOf("Hyde"), listOf("Soho")) + (0 until 5).map { listOf("Person #$it") }) lore.links(names, at).forEach { l ->
            append(l.other).append(l.kind).append(l.text)
            chapter(l.chapter)
            l.person?.let(::person)
            l.topic?.let(::topic)
        }
        for (word in listOf("Hyde", "Soho", "Alias", "Quarter", "Person", "Thing")) lore.find(word, at).let { f ->
            f.people.forEach(::person)
            f.topics.forEach(::topic)
        }
        Recap.chapter(lore, at)?.let(::chapter)
    }

    @Test
    fun atEverySentenceOnlyFinishedChaptersShow() {
        for (at in -3..60) {
            val seen = everything(marked, at)
            for (chapter in 0 until 5) {
                val passed = at >= chapter * 10 + 10
                assertEquals("chapter $chapter at sentence $at", passed, "#$chapter" in seen)
            }
        }
    }

    @Test
    fun theLastSentenceOfAChapterIsNotEnough() {
        assertTrue(marked.read(9).isEmpty())
        assertTrue(marked.people(9).isEmpty())
        assertEquals(listOf(0), marked.read(10).map { it.index })
        assertEquals("the last chapter waits for the end of the book", 4, marked.read(49).size)
        assertEquals(5, marked.read(50).size)
    }

    @Test
    fun knownPeopleKeepTheirOldDescription() {
        val hyde = marked.people(25).first { it.name == "Hyde" }
        assertEquals("Role #1", hyde.role)
        assertEquals("Portrait #1", hyde.portrait?.entry?.portrait)
        assertEquals(listOf("Alias #0", "Alias #1"), hyde.otherNames)
        assertEquals("Text #1", marked.topics(25).first { it.name == "Soho" }.text)
    }

    @Test
    fun chaptersWithoutAUsableEndWaitForTheEndOfTheBook() {
        val lore = Texts.lore(
            50,
            LoreChapter(0, "No end", 0, 0, "s"), LoreChapter(1, "Backwards", 20, 10, "s"),
            LoreChapter(2, "Empty", 5, 5, "s"), LoreChapter(3, "Beyond the book", 30, 51, "s"), LoreChapter(4, "Negative", -1, -1, "s"),
        )
        for (at in 0 until 50) assertTrue("at $at", lore.read(at).isEmpty())
        assertEquals(5, lore.read(50).size)
    }

    @Test
    fun knowledgeOfAnotherVersionDoesNotFit() {
        val text = Texts.book(head("One"), para("A.", "B."))
        fun lore(version: String, sentences: Int) = Lore("k", version, "en", emptyList(), sentences)
        assertTrue(lore("v1", 3).fits(text))
        assertFalse(lore("v2", 3).fits(text))
        assertFalse(lore("v1", 4).fits(text))
        assertFalse("an unknown version is no version", lore("", 3).fits(text))
    }

    /** The demo book has the word LATER in every chapter after the position on the screenshots. */
    @Test
    fun theDemoKnowledgeKeepsItsSecrets() {
        val lore = ReadJson.knowledge(DemoKnowledge.json(), DemoText.sentences.size)
        assertTrue(lore.fits(ReadJson.book(DemoText.text())))
        for (at in 0..DemoText.starts[5] - 1) {
            val shown = lore.people(at).flatMap { p -> p.scenes.map { it.entry.toString() } } + lore.topics(at).map { it.text } + lore.read(at).map { it.summary }
            assertTrue("at $at", shown.none { "LATER" in it })
        }
        assertTrue(lore.read(DemoText.starts[5]).any { "LATER" in it.summary })
        assertEquals(10, lore.read(DemoText.sentences.size).size)
    }

    // ---- Characters ----

    private fun chapter(i: Int, vararg people: LoreCharacter, terms: List<LoreTerm> = emptyList(), relations: List<LoreRelation> = emptyList()) =
        LoreChapter(i, "Chapter $i", i * 10, i * 10 + 10, "", people.toList(), terms, relations)

    @Test
    fun aNewNameJoinsThroughItsAlias() {
        val lore = Texts.lore(
            30,
            chapter(0, LoreCharacter("The lawyer", role = "Lawyer")),
            chapter(1, LoreCharacter("Mr. Utterson", listOf("the lawyer"), "Lawyer in London")),
            chapter(2, LoreCharacter("mr. utterson", role = "")),
        )
        assertEquals("The lawyer", lore.people(10).single().name)
        val person = lore.people(30).single()
        assertEquals("mr. utterson", person.name)
        assertEquals(listOf("The lawyer"), person.otherNames)
        assertEquals("Lawyer in London", person.role)
        assertEquals(3, person.scenes.size)
    }

    /** Hyde and Jekyll are two entries as long as the book has them as two, even if one is called the other. */
    @Test
    fun twoPeopleInOneChapterStayTwo() {
        val lore = Texts.lore(
            20,
            chapter(0, LoreCharacter("Hyde"), LoreCharacter("Jekyll")),
            chapter(1, LoreCharacter("Hyde", listOf("Jekyll")), LoreCharacter("Jekyll", listOf("Hyde"))),
        )
        assertEquals(listOf("Hyde", "Jekyll"), lore.people(20).map { it.name })
        assertEquals(listOf(2, 2), lore.people(20).map { it.scenes.size })
    }

    @Test
    fun theCastPutsTheLatestFirst() {
        val lore = Texts.lore(
            40,
            chapter(0, LoreCharacter("Enfield"), LoreCharacter("Utterson"), LoreCharacter("Hyde", appears = false)),
            chapter(1, LoreCharacter("Utterson"), LoreCharacter("Hyde")),
            chapter(2, LoreCharacter("Lanyon"), LoreCharacter("Enfield", appears = false), LoreCharacter("The Queen", appears = false)),
        )
        val cast = lore.cast(30)
        assertEquals(listOf("Utterson", "Hyde", "Lanyon"), cast.recent.map { it.name })
        assertEquals("only mentioned lately", listOf("Enfield"), cast.others.map { it.name })
        assertEquals(listOf("The Queen"), cast.mentioned.map { it.name })
        assertEquals("so far only mentioned", listOf("Hyde"), lore.cast(10).mentioned.map { it.name })
        assertTrue(lore.cast(9).isEmpty)
    }

    // ---- Relations ----

    @Test
    fun relationsAreSeenFromBothSides() {
        val lore = Texts.lore(
            20,
            chapter(0, LoreCharacter("Mr. Utterson", listOf("the lawyer")), LoreCharacter("Jekyll"), relations = listOf(LoreRelation("the lawyer", "friend of", "Jekyll", "old"))),
            chapter(1, LoreCharacter("Mr. Utterson"), terms = listOf(LoreTerm("The will", emptyList(), TermKind.OBJECT, "t")), relations = listOf(
                LoreRelation("Mr. Utterson", "keeper of", "the will", "In his safe."), LoreRelation("Mr. Utterson", "friend of", "Jekyll", "new"), LoreRelation("Mr. Utterson", "customer of", "A tailor", ""),
            )),
        )
        val links = lore.links(listOf("Mr. Utterson", "the lawyer"), 20)
        assertEquals(listOf("A tailor", "Jekyll", "The will"), links.map { it.other })
        assertEquals("only the latest state", "new", links[1].text)
        assertNotNull(links[1].person)
        assertNotNull(links[2].topic)
        assertNull("no card for the tailor", links[0].person)
        assertTrue(links.all { it.worded })
        val back = lore.links(listOf("Jekyll"), 20).single()
        assertEquals("Mr. Utterson", back.other)
        assertEquals("friend of", back.kind)
        assertFalse("worded from the other side", back.worded)
        assertEquals("old", lore.links(listOf("Jekyll"), 10).single().text)
    }

    // ---- Looking up a word ----

    @Test
    fun aTappedWordFindsNamesAndPartsOfThem() {
        val lore = Texts.lore(10, chapter(0, LoreCharacter("Mr. Gabriel Utterson", listOf("the lawyer")), LoreCharacter("Sir Danvers Carew"), terms = listOf(LoreTerm("Cavendish Square", emptyList(), TermKind.PLACE, "t"))))
        fun found(word: String) = lore.find(word, 10).let { f -> f.people.map { it.name } + f.topics.map { it.name } }
        assertEquals(listOf("Mr. Gabriel Utterson"), found("Utterson"))
        assertEquals(listOf("Mr. Gabriel Utterson"), found("Utterson\u2019s"))
        assertEquals(listOf("Mr. Gabriel Utterson"), found("lawyer"))
        assertEquals(listOf("Sir Danvers Carew"), found("CAREW"))
        assertEquals(listOf("Cavendish Square"), found("square"))
        for (nothing in listOf("Mr", "Sir", "the", "a", "", "Utter", "Poole")) assertEquals(nothing, emptyList<String>(), found(nothing))
        assertEquals(0, lore.find("Utterson", 9).size)
    }

    @Test
    fun findsTheWordUnderAFinger() {
        val text = "\u201cMr. Utterson\u2019s by-street,\u201d he said."
        assertEquals("Utterson", Lore.wordAt(text, text.indexOf("tters")))
        assertEquals("by-street", Lore.wordAt(text, text.indexOf("street")))
        assertEquals("the end of a word still counts", "Mr", Lore.wordAt(text, 3))
        assertNull(Lore.wordAt(text, 0))
        assertNull(Lore.wordAt("", 0))
        assertNull(Lore.wordAt(text, 99))
    }

    @Test
    fun passagesStopBeforeTheSentence() {
        val text = Texts.book(para("Hyde came.", "Nobody saw Hyde\u2019s face.", "Hydes are rare.", "HYDE left.", "Hyde again."))
        assertEquals(listOf(0, 1, 3), Lore.passages(text, "Hyde", 0, 4))
        assertEquals(listOf(1), Lore.passages(text, "Hyde", 1, 3))
        assertEquals(emptyList<Int>(), Lore.passages(text, "Hyde", 3, 3))
        assertEquals(listOf(0, 1, 3, 4), Lore.passages(text, "Hyde", -5, 99))
    }

    // ---- Reading the file ----

    @Test
    fun readsTheFormatOfTheServer() {
        val lore = ReadJson.knowledge(
            """{"format":1,"key":"k","textVersion":"v1","language":"en","madeWith":"openai","later":{},"chapters":[
                {"index":1,"title":"Two","from":5,"until":9,"summary":null,"characters":[{"name":"Poole","appears":false}],"terms":[{"name":"Soho","kind":"PLACE","text":"t"},{"name":"X","kind":"riddle","text":"t"}],"relations":[{"a":"Poole","kind":"butler of","b":""}]},
                {"index":0,"title":"One","from":0,"until":5,"summary":"s","new":1}]}""",
            9,
        )
        val read = lore.read(9)
        assertEquals("in reading order", listOf("One", "Two"), read.map { it.title })
        assertEquals("", read[1].summary)
        assertFalse(read[1].characters.single().appears)
        assertEquals(listOf(TermKind.PLACE, TermKind.CONCEPT), read[1].terms.map { it.kind })
        assertTrue("half a relation is none", read[1].relations.isEmpty())
        assertTrue(ReadJson.knowledge("{}", 9).isEmpty)
    }
}
