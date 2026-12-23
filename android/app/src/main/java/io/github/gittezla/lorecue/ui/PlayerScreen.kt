package io.github.gittezla.lorecue.ui

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.BookTimeline
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.TimeText
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The player. It also shows a book that is not loaded in the playback service at the moment, with the stored
 * position; playing loads it.
 */
internal class PlayerScreen(host: Shell, private val itemId: String) : Screen(host) {
    override val showsMini = false
    override val route = "player $itemId"

    private var book: Book? = lorecue.db.book(itemId)
    private var stored = 0.0
    private var ticks = 0
    private var recap = false

    /** Start of the chapter the slider showed when it was grabbed. The next one can begin while dragging. */
    private var dragStart = -1.0

    /** Audio time of the reading position if somebody read on after listening. */
    private var ahead: Double? = null

    private val cover = CoverView(ctx, centred = true)
    private val title = ctx.text(type = Type.BOOK_TITLE, lines = 2).apply { gravity = Gravity.CENTER }
    private val author = ctx.text(type = Type.LABEL, color = R.color.ink_muted, lines = 1).apply { gravity = Gravity.CENTER }
    private val chapter = ctx.text(type = Type.LABEL_MEDIUM, lines = 1).apply { gravity = Gravity.CENTER }
    private val slider = BookSlider(ctx).apply {
        step = 30
        contentDescription = s(R.string.position_in_chapter)
    }
    private val elapsed = ctx.text(type = Type.SMALL, color = R.color.ink_muted)
    private val remaining = ctx.text(type = Type.SMALL, color = R.color.ink_muted)
    private val total = ctx.text(type = Type.SMALL, color = R.color.ink_muted).apply { gravity = Gravity.CENTER }
    private val toggle = ctx.iconButton(R.drawable.ic_play, s(R.string.play), color = R.color.on_accent) { host.player.toggle(itemId) }.apply { background = ctx.round(R.color.accent) }
    private val back = SkipButton(R.drawable.ic_jump_back) { jump(-lorecue.prefs.jumpBack) }
    private val forward = SkipButton(R.drawable.ic_jump_forward) { jump(lorecue.prefs.jumpForward) }
    private val speed = Tool(R.drawable.ic_speed) { chooseSpeed() }
    private val sleep = Tool(R.drawable.ic_sleep) { chooseSleep() }
    private val chapters = Tool(R.drawable.ic_list) { host.open(ChaptersScreen(host, itemId)) }.apply { label.text = s(R.string.chapters) }
    private val reading = Tool(R.drawable.ic_follow) { if (lorecue.read.entryForItem(itemId)?.followsLater == true) host.explainFollow(itemId) else host.read(itemId) }
    private val people = Tool(R.drawable.ic_person) { withText { key, title -> host.open(LoreScreen(host, key, title, reach, LoreScreen.PEOPLE)) } }.apply { label.text = s(R.string.characters) }
    private val ask = Tool(R.drawable.ic_question) { withText { key, title -> host.open(AskScreen(host, key, title, reach)) } }.apply { label.text = s(R.string.ask_short) }
    private val textTools = tools(reading, people, ask)
    private val recapBox = ctx.column()
    private val resume = ctx.button("", Kind.OUTLINED, R.drawable.ic_book) {
        ahead?.let {
            host.player.playBook(itemId, it, Note.FROM_TEXT)
            ahead = null
            onTick()
        }
    }
    private val message = ctx.text(type = Type.LABEL, color = R.color.ink_muted).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private val reach = HeardReach { position() }

    private val story = ctx.button(s(if (ctx.tight) R.string.story else R.string.story_so_far), Kind.TEXT, R.drawable.ic_story) {
        withText { key, title -> host.open(LoreScreen(host, key, title, reach, LoreScreen.STORY)) }
    }

    override val view: View = ctx.column {
        add(ctx.topBar("", { host.onBack() }, story, ctx.iconButton(R.drawable.ic_recap, s(R.string.position_history)) { host.open(HistoryScreen(host, itemId, book?.title.orEmpty())) }))
        val page = Page(ctx, bottom = 16)
        val tight = ctx.tight
        val small = ctx.resources.configuration.screenWidthDp < 360
        val skip = if (small) TOUCH else 56
        val gap = if (small) 2 else 8
        page.content.apply {
            gravity = Gravity.CENTER_HORIZONTAL
            // On low screens the cover gives way, so that the controls fit without scrolling
            val size = ctx.dp((ctx.resources.configuration.screenHeightDp - 520).coerceIn(120, 320))
            add(View(ctx), MATCH, 0, weight = 1f)
            add(cover, MATCH, size)
            add(title, top = 20)
            add(author, top = 4)
            add(View(ctx), MATCH, 0, weight = 1f)
            add(chapter, top = 16)
            add(slider, top = 2)
            add(ctx.row {
                add(elapsed, 0, WRAP, weight = 1f)
                if (!tight) add(total, WRAP)
                add(remaining.apply { gravity = Gravity.END }, 0, WRAP, weight = 1f)
            })
            if (tight) add(total, WRAP)
            add(ctx.row {
                gravity = Gravity.CENTER
                add(ctx.iconButton(R.drawable.ic_chapter_back, s(R.string.chapter_back)) { chapterStep(-1) }, ctx.dp(TOUCH), ctx.dp(TOUCH))
                add(back, ctx.dp(skip), ctx.dp(skip), start = gap, end = gap + 4)
                add(toggle, ctx.dp(68), ctx.dp(68))
                add(forward, ctx.dp(skip), ctx.dp(skip), start = gap + 4, end = gap)
                add(ctx.iconButton(R.drawable.ic_chapter_next, s(R.string.chapter_next)) { chapterStep(1) }, ctx.dp(TOUCH), ctx.dp(TOUCH))
            }, top = 12)
            add(message, top = 8)
            add(resume, WRAP, top = 4)
            add(recapBox, top = 8)
            line(top = 12)
            add(tools(speed, sleep, chapters), top = 6)
            add(textTools)
        }
        add(page, MATCH, 0, weight = 1f)
    }

    init {
        slider.onPreview = { at ->
            if (dragStart < 0) dragStart = scope(position()).first
            elapsed.text = TimeText.clock(at.toDouble())
        }
        slider.onCommit = { at ->
            val start = if (dragStart < 0) scope(position()).first else dragStart
            dragStart = -1.0
            move(start + at, Note.SEEK)
        }
        slider.onCancel = { dragStart = -1.0 }
    }

    private val service get() = host.player.service?.takeIf { it.book?.id == itemId }

    private fun position(): Double = service?.position() ?: stored

    private fun withText(go: (String, String) -> Unit) {
        lorecue.read.entryForItem(itemId)?.let { go(it.key, book?.title ?: it.title) }
    }

    private fun refreshStored() {
        val p = lorecue.db.progress(itemId)
        stored = p?.time ?: 0.0
        ahead = lorecue.read.readAheadFor(itemId, p)
    }

    /** What the slider covers: the current chapter, or the whole book without chapters. */
    private fun scope(position: Double): Pair<Double, Double> {
        val b = book ?: return 0.0 to 0.0
        val c = BookTimeline.chapterAt(b.chapters, position)
        return if (c != null && c.end > c.start) c.start to c.end else 0.0 to b.duration
    }

    private fun updateTools() {
        val entry = lorecue.read.entryForItem(itemId)
        story.visibility = if (entry != null && lorecue.read.hasLore(entry.key)) View.VISIBLE else View.GONE
        textTools.visibility = if (entry != null) View.VISIBLE else View.GONE
        if (entry != null) {
            reading.label.text = s(if (entry.timed || entry.followsLater) R.string.read_along else R.string.read)
            people.visibility = if (lorecue.read.hasLore(entry.key)) View.VISIBLE else View.GONE
            ask.visibility = if (lorecue.prefs.canAsk) View.VISIBLE else View.GONE
            recap = lorecue.recapDue(entry)
        }
        recapBox.removeAllViews()
        if (entry != null && recap) recapBox.add(ctx.recapRow({ host.open(RecapScreen(host, entry.key, book?.title ?: entry.title, reach)) }) {
            lorecue.read.closeRecap(entry.key)
            recap = false
            onTick()
        })
    }

    override fun onShow() {
        refreshStored()
        updateTools()
        if (book?.hasDetail != true) host.background({ runCatching { lorecue.refreshBook(itemId) }.getOrNull() }) {
            if (it != null) book = it
            onTick()
        }
        onTick()
    }

    override fun onDataChanged() {
        book = lorecue.db.book(itemId) ?: book
        refreshStored()
        updateTools()
        onTick()
    }

    override fun onTick() {
        val b = book ?: return
        val service = service
        val position = position()
        val wants = service?.wantsToPlay == true
        if (++ticks % 6 == 0) ahead = lorecue.read.readAheadFor(itemId, lorecue.db.progress(itemId))
        if (wants) recap = false
        recapBox.visibility = if (recap) View.VISIBLE else View.GONE
        resume.visibility = if (ahead != null && !wants) View.VISIBLE else View.GONE
        ahead?.let { resume.text = s(R.string.listen_from_reading, TimeText.clock(it)) }
        cover.show(lorecue, b)
        title.text = b.title
        author.text = b.author
        val now = BookTimeline.chapterAt(b.chapters, position)?.title
        chapter.text = now.orEmpty()
        chapter.visibility = if (now.isNullOrBlank()) View.GONE else View.VISIBLE
        val (start, end) = scope(position)
        if (!slider.dragging) {
            slider.max = (end - start).roundToInt().coerceAtLeast(1)
            slider.value = (position - start).roundToInt()
            elapsed.text = TimeText.clock(position - start)
        }
        remaining.text = TimeText.clock(end - start)
        val pace = service?.speed ?: lorecue.prefs.speed
        total.text = s(R.string.time_left_in_book, TimeText.span((b.duration - position).coerceAtLeast(0.0) / pace))
        toggle.showsPlaying(wants)
        back.show(lorecue.prefs.jumpBack, R.plurals.skip_back)
        forward.show(lorecue.prefs.jumpForward, R.plurals.skip_forward)
        speed.show(s(R.string.speed_value, speedText(pace)), pace != 1f)
        val left = service?.sleepRemaining()
        sleep.show(
            when {
                left == null -> s(R.string.sleep_timer)
                left < 0 -> s(R.string.sleep_chapter)
                else -> TimeText.clock(left.toDouble())
            },
            left != null,
        )
        val error = service?.lastError ?: host.player.loadError(itemId)
        message.setTextColor(ctx.getColor(if (error != null) R.color.danger else R.color.ink_muted))
        val said = error ?: if (wants && service?.isPlaying != true) s(R.string.loading) else ""
        if (message.text.toString() != said) message.text = said
        message.visibility = if (said.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun move(time: Double, note: Note) {
        val b = book ?: return
        host.moveTo(itemId, time.coerceIn(0.0, b.duration), note)
        refreshStored()
        updateTools()
        onTick()
    }

    private fun jump(seconds: Int) = move(position() + seconds, Note.SEEK)

    /** Back first goes to the start of the current chapter, then to the one before. */
    private fun chapterStep(direction: Int) {
        val b = book ?: return
        if (b.chapters.isEmpty()) return
        val position = position()
        val index = b.chapters.indexOf(BookTimeline.chapterAt(b.chapters, position)).coerceAtLeast(0)
        val target = when {
            direction > 0 -> b.chapters.getOrNull(index + 1)?.start ?: return
            position - b.chapters[index].start > 5 -> b.chapters[index].start
            else -> b.chapters.getOrNull(index - 1)?.start ?: 0.0
        }
        move(target, Note.CHAPTER)
    }

    private fun chooseSpeed() {
        val menu = PopupMenu(ctx, speed)
        SPEEDS.forEachIndexed { i, v -> menu.menu.add(0, i, i, speedText(v)) }
        menu.setOnMenuItemClickListener {
            val v = SPEEDS[it.itemId]
            host.player.service?.setSpeed(v) ?: run { lorecue.prefs.speed = v }
            onTick()
            true
        }
        menu.show()
    }

    private fun chooseSleep() {
        val service = service ?: return host.toast(R.string.sleep_needs_playback)
        val menu = PopupMenu(ctx, sleep)
        MINUTES.forEachIndexed { i, m -> menu.menu.add(0, i, i, if (m == 0) s(R.string.off) else n(R.plurals.minutes, m)) }
        menu.menu.add(0, MINUTES.size, MINUTES.size, R.string.sleep_at_chapter_end)
        menu.setOnMenuItemClickListener {
            if (it.itemId == MINUTES.size) service.sleepAtChapterEnd() else service.sleepIn(MINUTES[it.itemId])
            onTick()
            true
        }
        menu.show()
    }

    // ---- Parts ----

    private fun tools(vararg items: Tool): LinearLayout = ctx.row {
        for (item in items) add(item, 0, WRAP, weight = 1f)
    }

    /** An icon with its name or value below. */
    private inner class Tool(icon: Int, onClick: () -> Unit) : LinearLayout(ctx) {
        private val image = ImageView(ctx).apply {
            setImageResource(icon)
            setColorFilter(ctx.getColor(R.color.ink))
        }
        val label: TextView = ctx.text(type = Type.SMALL, lines = 1)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = ctx.dp(64)
            pad(4, 8)
            add(image, ctx.dp(24), ctx.dp(24))
            add(label, WRAP, top = 4)
            background = ctx.ripple()
            isFocusable = true
            setOnClickListener { onClick() }
        }

        fun show(text: String, active: Boolean) {
            if (label.text.toString() != text) label.text = text
            val color = ctx.getColor(if (active) R.color.accent else R.color.ink)
            label.setTextColor(color)
            image.setColorFilter(color)
        }
    }

    /** A turning arrow with the number of seconds in it. */
    private inner class SkipButton(icon: Int, onClick: () -> Unit) : FrameLayout(ctx) {
        private val number = ctx.text(type = Type.SMALL).apply {
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 11f)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            addView(ImageView(ctx).apply {
                setImageResource(icon)
                setColorFilter(ctx.getColor(R.color.ink))
            }, LayoutParams(ctx.dp(38), ctx.dp(38), Gravity.CENTER))
            addView(number, LayoutParams(MATCH, WRAP, Gravity.CENTER).apply { topMargin = ctx.dp(2) })
            background = ctx.ripple(round = true)
            isFocusable = true
            setOnClickListener { onClick() }
        }

        fun show(seconds: Int, label: Int) {
            if (number.text.toString() == "$seconds") return
            number.text = "$seconds"
            contentDescription = n(label, seconds)
        }
    }

    companion object {
        val SPEEDS = listOf(0.75f, 0.9f, 1.0f, 1.1f, 1.2f, 1.25f, 1.3f, 1.4f, 1.5f, 1.75f, 2.0f, 2.5f)
        private val MINUTES = listOf(0, 5, 10, 15, 30, 45, 60, 90)

        /** "1x", "1.25x". */
        fun speedText(speed: Float): String = String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.') + "x"
    }
}

/** The chapters of an audiobook, for jumping. */
internal class ChaptersScreen(host: Shell, private val itemId: String) : Screen(host) {
    override val showsMini = false
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.chapters), { host.onBack() }))
        add(page, MATCH, 0, weight = 1f)
    }

    override fun onShow() {
        val b = lorecue.db.book(itemId) ?: return
        val time = host.player.service?.takeIf { it.book?.id == itemId }?.position() ?: lorecue.db.progress(itemId)?.time ?: 0.0
        val now = BookTimeline.chapterAt(b.chapters, time)
        page.content.removeAllViews()
        if (b.chapters.isEmpty()) page.content.add(ctx.text(s(R.string.chapters_none), color = R.color.ink_muted), top = 8)
        var current: View? = null
        for (c in b.chapters) {
            val here = c === now
            val row = ctx.item(c.title, if (here) s(R.string.you_are_here) else "", value = TimeText.clock(c.end - c.start), color = if (here) R.color.accent else R.color.ink) {
                if (!here) host.moveTo(itemId, c.start, Note.CHAPTER)
                host.onBack()
            }
            page.content.add(row)
            if (here) current = row
        }
        current?.let { row -> page.post { page.scrollTo(0, (row.top - page.height / 3).coerceAtLeast(0)) } }
    }
}
