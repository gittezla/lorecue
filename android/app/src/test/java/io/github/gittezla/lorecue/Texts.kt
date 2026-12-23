package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.Lore
import io.github.gittezla.lorecue.core.LoreChapter
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.data.ReadJson
import org.json.JSONArray
import org.json.JSONObject

/** Small texts in the format of the Lorecue server, for tests. */
internal object Texts {
    class Para(val sentences: List<String>, val times: List<Double>? = null, val heading: Boolean = false, val image: Int = -1, val styles: String = "")

    fun para(vararg sentences: String) = Para(sentences.toList())
    fun head(title: String) = Para(listOf(title), heading = true)

    fun json(paragraphs: List<Para>, key: String = "k", itemId: String = "", title: String = "Sample", version: String = "v1", duration: Double = 0.0, chapters: List<Pair<String, Int>> = emptyList(), images: List<Pair<Int, Int>> = emptyList()): String =
        JSONObject().put("format", 1).put("key", key).put("itemId", itemId).put("title", title).put("version", version).put("duration", duration)
            .put("chapters", JSONArray(chapters.map { JSONObject().put("title", it.first).put("paragraph", it.second) }))
            .put("images", JSONArray(images.map { JSONObject().put("w", it.first).put("h", it.second) }))
            .put("paragraphs", JSONArray(paragraphs.map { p ->
                JSONObject().put("heading", p.heading).put("sentences", JSONArray(p.sentences)).apply {
                    p.times?.let { put("times", JSONArray(it)) }
                    if (p.image >= 0) put("image", p.image)
                    if (p.styles.isNotEmpty()) put("styles", JSONArray(p.styles))
                }
            })).toString()

    fun book(vararg paragraphs: Para, version: String = "v1"): ReadBook = ReadJson.book(json(paragraphs.toList(), version = version))

    /** Eight sentences in four paragraphs. Front matter, one sentence and the appendix are not spoken. */
    val TIMED = listOf(
        Para(listOf("Title page."), listOf(-1.0)),
        Para(listOf("Chapter 1"), listOf(10.0), heading = true),
        Para(listOf("First sentence.", "Second sentence.", "Third without time."), listOf(12.5, 20.0, -1.0)),
        Para(listOf("Fourth sentence, chapter two.", "Fifth sentence.", "Appendix."), listOf(40.0, 55.5, -1.0)),
    )
    val TIMED_CHAPTERS = listOf("Front matter" to 0, "Chapter 1" to 1, "Chapter 2" to 3)

    fun timed(): ReadBook = ReadJson.book(json(TIMED, itemId = "item", duration = 100.0, chapters = TIMED_CHAPTERS))

    fun lore(sentences: Int, vararg chapters: LoreChapter) = Lore("k", "v1", "en", chapters.toList(), sentences)
}
