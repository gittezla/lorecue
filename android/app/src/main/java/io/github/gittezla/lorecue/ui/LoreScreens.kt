package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.isNotEmpty
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Lore
import io.github.gittezla.lorecue.core.LoreChapter
import io.github.gittezla.lorecue.core.Recap
import io.github.gittezla.lorecue.core.TermKind

/*
 * The pages with book knowledge. They only get at it through [Lore] with the limit from [Knowledge.until], so none of
 * them can show something from a chapter that is not finished yet, unless the user chose to see the whole book.
 */

/** A page that needs text and knowledge first. */
internal abstract class KnowledgeScreen(host: Shell, title: String, private val source: () -> Knowledge?) : Screen(host) {
    override val showsMini = false
    protected val page = Page(ctx)
    protected var known: Knowledge? = null
    private var shownUntil = -1

    override val view: View = ctx.column {
        add(ctx.topBar(title, { host.onBack() }))
        above(this)
        add(page, MATCH, 0, weight = 1f)
    }

    /** Something between the top bar and the page that does not scroll. */
    protected open fun above(box: LinearLayout) {}

    override fun onShow() {
        val ready = known
        if (ready != null) return render(ready)
        page.content.removeAllViews()
        page.content.add(ctx.text(s(R.string.loading), color = R.color.ink_muted), top = 8)
        host.background(source) {
            known = it
            if (it != null) render(it) else {
                page.content.removeAllViews()
                page.content.add(ctx.text(s(R.string.text_failed)), top = 8)
            }
        }
    }

    /** Playback can finish a chapter while the page is open. */
    override fun onTick() {
        val k = known ?: return
        if (limit(k) != shownUntil) render(k)
    }

    protected open fun limit(k: Knowledge): Int = k.until

    protected fun render(k: Knowledge) {
        val until = limit(k)
        // The position moves with every spoken sentence, but only a finished chapter changes what is shown
        if (shownUntil >= 0 && page.content.isNotEmpty() && live && k.lore?.read(until)?.size == k.lore?.read(shownUntil)?.size) {
            shownUntil = until
            return
        }
        shownUntil = until
        live = true
        page.content.removeAllViews()
        page.content.show(k, until)
    }

    /** The page is up to date except for the position. false forces the next [render] to build it again. */
    protected var live = false

    protected fun refresh() {
        live = false
        known?.let(::render)
    }

    protected abstract fun LinearLayout.show(k: Knowledge, until: Int)

    protected fun open(p: Lore.Person) = known?.let { k -> host.open(PersonScreen(host, k, p.name)) }
    protected fun open(t: Lore.Topic) = known?.let { k -> host.open(TopicScreen(host, k, t.name)) }

    protected fun LinearLayout.people(title: Int, list: List<Lore.Person>) {
        if (list.isEmpty()) return
        add(ctx.heading(s(title)), top = 20, bottom = 2)
        for (p in list) add(ctx.item(p.name, p.role, initials = initials(p.name)) { open(p) })
    }

    protected fun LinearLayout.topics(title: Int, list: List<Lore.Topic>) {
        if (list.isEmpty()) return
        add(ctx.heading(s(title)), top = 20, bottom = 2)
        for (t in list) add(ctx.item(t.name, t.text, t.kind.icon, secondLines = 2) { open(t) })
    }

    protected fun LinearLayout.links(k: Knowledge, names: List<String>, until: Int) {
        val links = k.lore?.links(names, until).orEmpty()
        if (links.isEmpty()) return
        add(ctx.heading(s(R.string.relations)), top = 28, bottom = 2)
        for (l in links) {
            // "friend of Dr. Jekyll" on this side, "Dr. Jekyll friend of Mr. Utterson" if the entry was written from the other
            val title = SpannableString(if (l.worded) "${l.kind} ${l.other}" else "${l.other} ${l.kind} ${names[0]}")
            val at = if (l.worded) title.length - l.other.length else 0
            title.setSpan(StyleSpan(Typeface.BOLD), at, at + l.other.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val go: (() -> Unit)? = l.person?.let { { open(it) } } ?: l.topic?.let { { open(it) } }
            add(ctx.item(title, l.text, onClick = go))
        }
    }

    protected fun chapterName(c: LoreChapter): String = c.title.ifBlank { s(R.string.chapter_number, c.index + 1) }
}

/** Story, characters, and places and terms up to the position, on three tabs. */
internal class LoreScreen(host: Shell, private val key: String, title: String, reach: Reach, private var tab: Int = STORY) :
    KnowledgeScreen(host, title, { Knowledge.load(host.lorecue, key, title, reach) }) {

    private lateinit var limitText: android.widget.TextView
    private lateinit var showAll: MaterialButton

    override fun above(box: LinearLayout) {
        // Called while the base class is being set up, so everything it needs is created here
        val tabs = TabLayout(ctx).apply {
            setBackgroundColor(ctx.getColor(R.color.ground))
            tabMode = TabLayout.MODE_SCROLLABLE
            setSelectedTabIndicatorColor(ctx.getColor(R.color.accent))
            setTabTextColors(ctx.getColor(R.color.ink_muted), ctx.getColor(R.color.ink))
            tabGravity = TabLayout.GRAVITY_START
            for (label in listOf(R.string.story, R.string.characters, R.string.places_and_terms)) addTab(newTab().setText(label), false)
        }
        limitText = ctx.text(type = Type.SMALL, color = R.color.ink_muted)
        showAll = ctx.button(s(R.string.show_all), Kind.TEXT) { host.switchShowAll(key) { refresh() } }
        box.add(tabs)
        box.add(ctx.row {
            add(limitText, 0, WRAP, weight = 1f)
            add(showAll, WRAP, start = 8)
        }, start = EDGE, end = 8, top = 4)
        this.tabs = tabs
    }

    private lateinit var tabs: TabLayout
    private var wired = false

    override fun onShow() {
        if (!wired) {
            wired = true
            tabs.getTabAt(tab)?.select()
            tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(t: TabLayout.Tab) {
                    tab = t.position
                    page.scrollTo(0, 0)
                    refresh()
                }

                override fun onTabUnselected(t: TabLayout.Tab) = Unit
                override fun onTabReselected(t: TabLayout.Tab) = Unit
            })
        }
        super.onShow()
    }

    override fun LinearLayout.show(k: Knowledge, until: Int) {
        val read = k.lore?.read(until).orEmpty()
        limitText.text = if (k.all) s(R.string.showing_all) else read.lastOrNull()?.let { s(R.string.known_up_to, chapterName(it)) }.orEmpty()
        showAll.text = s(if (k.all) R.string.hide_again else R.string.show_all)
        showAll.visibility = if (k.lore == null || k.lore.isEmpty) View.GONE else View.VISIBLE
        when {
            k.lore == null || k.lore.isEmpty -> add(ctx.text(s(R.string.no_knowledge)), top = 16)
            read.isEmpty() -> add(ctx.text(s(R.string.nothing_known_yet)), top = 16)
            tab == STORY -> story(k, read)
            tab == PEOPLE -> {
                val cast = k.lore.cast(until)
                if (cast.isEmpty) add(ctx.text(s(R.string.nobody_known_yet)), top = 16)
                people(R.string.cast_recent, cast.recent)
                people(R.string.cast_others, cast.others)
                people(R.string.cast_mentioned, cast.mentioned)
            }
            else -> {
                val topics = k.lore.topics(until)
                if (topics.isEmpty()) add(ctx.text(s(R.string.no_topics_yet)), top = 16)
                for ((kind, list) in topics.groupBy { it.kind }.toSortedMap()) topics(kind.label, list)
            }
        }
    }

    /** The latest chapter in full, the ones before it as a list, newest first. */
    private fun LinearLayout.story(k: Knowledge, read: List<LoreChapter>) {
        val told = read.filter { it.summary.isNotBlank() }
        val latest = told.lastOrNull() ?: return add(ctx.text(s(R.string.nothing_known_yet)), top = 16).let { }
        add(ctx.text(s(if (k.all) R.string.last_chapter else R.string.last_finished_chapter), Type.SMALL, R.color.ink_muted), top = 20)
        add(ctx.heading(chapterName(latest)), top = 2)
        prose(latest.summary, top = 8)
        add(ctx.button(s(R.string.who_was_there), Kind.TEXT) { host.open(ChapterLoreScreen(host, k, latest.index)) }.apply { setPadding(0, 0, ctx.dp(12), 0) }, WRAP, top = 4)
        val before = told.dropLast(1).asReversed()
        if (before.isEmpty()) return
        line(top = 8)
        add(ctx.heading(s(R.string.earlier_chapters)), top = 20, bottom = 2)
        for (c in before) add(ctx.item(chapterName(c), c.summary, secondLines = 2) { host.open(ChapterLoreScreen(host, k, c.index)) })
    }

    companion object {
        const val STORY = 0
        const val PEOPLE = 1
        const val TOPICS = 2
    }
}

internal val TermKind.label: Int
    get() = when (this) {
        TermKind.PLACE -> R.string.kind_place
        TermKind.GROUP -> R.string.kind_group
        TermKind.OBJECT -> R.string.kind_object
        TermKind.EVENT -> R.string.kind_event
        TermKind.CONCEPT -> R.string.kind_concept
    }

internal val TermKind.icon: Int
    get() = when (this) {
        TermKind.PLACE -> R.drawable.ic_place
        TermKind.GROUP -> R.drawable.ic_group
        TermKind.OBJECT -> R.drawable.ic_object
        TermKind.EVENT -> R.drawable.ic_event
        TermKind.CONCEPT -> R.drawable.ic_text
    }

/** What happened in one finished chapter, and who and what was in it. */
internal class ChapterLoreScreen(host: Shell, k: Knowledge, private val index: Int) : KnowledgeScreen(host, host.context.getString(R.string.chapter_summary), { k }) {
    init {
        known = k
    }

    override fun LinearLayout.show(k: Knowledge, until: Int) {
        val c = k.lore?.read(until)?.firstOrNull { it.index == index } ?: return add(ctx.text(s(R.string.nothing_known_yet)), top = 8).let { }
        add(ctx.text(chapterName(c), Type.BOOK_TITLE), top = 8)
        prose(c.summary, top = 14)
        val names = c.characters.map { Lore.plain(it.name) }.toSet()
        people(R.string.in_this_chapter, k.lore.people(until).filter { p -> p.names.any { Lore.plain(it) in names } })
        val terms = c.terms.map { Lore.plain(it.name) }.toSet()
        topics(R.string.places_and_terms, k.lore.topics(until).filter { t -> t.names.any { Lore.plain(it) in terms } })
    }
}

/** Who somebody is, as of the position. */
internal class PersonScreen(host: Shell, k: Knowledge, private val name: String) : KnowledgeScreen(host, "", { k }) {
    init {
        known = k
    }

    override fun LinearLayout.show(k: Knowledge, until: Int) {
        val p = k.lore?.people(until)?.firstOrNull { p -> p.names.any { Lore.plain(it) == Lore.plain(name) } }
            ?: return add(ctx.text(s(R.string.nothing_known_yet)), top = 8).let { }
        add(ctx.text(p.name, Type.BOOK_TITLE), top = 4)
        if (p.role.isNotEmpty()) add(ctx.text(p.role, Type.BODY, R.color.ink_muted), top = 4)
        if (p.otherNames.isNotEmpty()) add(ctx.text(s(R.string.also_called, p.otherNames.joinToString(", ")), Type.SMALL, R.color.ink_muted), top = 4)
        p.portrait?.let {
            prose(it.entry.portrait, top = 16)
            add(ctx.text(s(R.string.as_of_chapter, chapterName(it.chapter)), Type.SMALL, R.color.ink_muted), top = 8)
        }
        links(k, p.names, until)
        if (p.story.isNotEmpty()) {
            add(ctx.heading(s(R.string.what_happened)), top = 28)
            for (scene in p.story.asReversed()) {
                add(ctx.text(chapterName(scene.chapter), Type.LABEL_MEDIUM), top = 14)
                prose(scene.entry.events, top = 4)
            }
        }
    }
}

/** A place, group, object, event or concept, as of the position. */
internal class TopicScreen(host: Shell, k: Knowledge, private val name: String) : KnowledgeScreen(host, "", { k }) {
    init {
        known = k
    }

    override fun LinearLayout.show(k: Knowledge, until: Int) {
        val t = k.lore?.topics(until)?.firstOrNull { t -> t.names.any { Lore.plain(it) == Lore.plain(name) } }
            ?: return add(ctx.text(s(R.string.nothing_known_yet)), top = 8).let { }
        add(ctx.text(t.name, Type.BOOK_TITLE), top = 4)
        if (t.otherNames.isNotEmpty()) add(ctx.text(s(R.string.also_called, t.otherNames.joinToString(", ")), Type.SMALL, R.color.ink_muted), top = 4)
        prose(t.text, top = 16)
        add(ctx.text(s(R.string.as_of_chapter, chapterName(t.chapter)), Type.SMALL, R.color.ink_muted), top = 8)
        links(k, t.names, until)
    }
}

/** Several characters and terms a tapped word can mean. */
internal class FoundScreen(host: Shell, k: Knowledge, private val word: String) : KnowledgeScreen(host, host.context.getString(R.string.look_up), { k }) {
    init {
        known = k
    }

    override fun LinearLayout.show(k: Knowledge, until: Int) {
        add(ctx.text(word, Type.BOOK_TITLE), top = 4)
        val found = k.lore?.find(word, until) ?: return
        people(R.string.characters, found.people)
        topics(R.string.places_and_terms, found.topics)
    }

    companion object {
        /** Opens the card directly if the word means exactly one thing. */
        fun open(host: Shell, k: Knowledge, word: String) {
            val found = k.lore?.find(word, k.until) ?: return
            when {
                found.size != 1 -> host.open(FoundScreen(host, k, word))
                found.people.isNotEmpty() -> host.open(PersonScreen(host, k, found.people[0].name))
                else -> host.open(TopicScreen(host, k, found.topics[0].name))
            }
        }
    }
}

/** "Where was I?" after a break: the last finished chapter and the sentences right before the position. */
internal class RecapScreen(host: Shell, key: String, title: String, reach: Reach) :
    KnowledgeScreen(host, host.context.getString(R.string.where_was_i), { Knowledge.load(host.lorecue, key, title, reach) }) {

    /** This is about the position, also for somebody who wants to see all. */
    override fun limit(k: Knowledge): Int = k.position

    override fun LinearLayout.show(k: Knowledge, until: Int) {
        add(ctx.text(k.title, Type.LABEL, R.color.ink_muted), top = 4)
        val passage = Recap.passage(k.text, until)
        if (passage.isEmpty()) {
            add(ctx.text(s(R.string.recap_start)), top = 16)
            return
        }
        Recap.chapter(k.lore, until)?.let { c ->
            add(ctx.text(s(R.string.last_finished_chapter), Type.SMALL, R.color.ink_muted), top = 16)
            add(ctx.heading(chapterName(c)), top = 2)
            prose(c.summary, top = 8)
        }
        val chapter = k.text.chapterTitle((until - 1).coerceAtLeast(0))
        add(ctx.text(s(R.string.recap_passage), Type.SMALL, R.color.ink_muted), top = 24)
        if (chapter != null) add(ctx.heading(chapter), top = 2)
        for (p in passage) add(ctx.text(p, Type.PROSE), top = 8)
    }
}

/** Lifts the limit for a book after a warning, or puts it back. */
internal fun Shell.switchShowAll(key: String, done: () -> Unit) {
    fun set(on: Boolean) {
        lorecue.read.showAll(key, on)
        done()
    }
    if (lorecue.read.showsAll(key)) return set(false)
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.show_all_title)
        .setMessage(R.string.show_all_text)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.show_all) { _, _ -> set(true) }
        .show()
}

/** The offer "Where was I?" after a long break, with a way to dismiss it. */
internal fun Context.recapRow(onOpen: () -> Unit, onDismiss: () -> Unit): LinearLayout = row {
    background = panel()
    setPadding(dp(14), dp(4), dp(4), dp(4))
    add(text(getString(R.string.recap_offer), Type.LABEL), 0, WRAP, weight = 1f)
    add(button(getString(R.string.where_was_i), Kind.TEXT) { onOpen() }, WRAP)
    add(iconButton(R.drawable.ic_close, getString(R.string.dismiss), color = R.color.ink_muted) { onDismiss() }, dp(TOUCH), dp(TOUCH))
}
