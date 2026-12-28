package io.github.gittezla.lorecue.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Lore
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.core.ReadPace
import io.github.gittezla.lorecue.core.ReadState
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.data.ReadStore
import io.github.gittezla.lorecue.sync.SyncReason
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The next page while following the audio. [target] is where the voice is. Pages with only an image have no sentence
 * and would be skipped, so each of them gets its turn and stays for a moment; while it does ([held]), no page turns.
 */
internal fun followTo(shown: Int, target: Int, held: Boolean, imageOnly: (Int) -> Boolean): Int = when {
    held -> shown
    target > shown + 1 && target - shown <= IMAGE_PAGES + 1 && imageOnly(shown + 1) -> shown + 1
    else -> target
}

/** So many image pages in a row are shown while following; a larger distance is a jump in the audio. */
private const val IMAGE_PAGES = 4

/**
 * The text of a book in pages. With an audiobook it follows playback, highlights the spoken sentence and turns the
 * pages by itself. Whoever turns a page reads on without the audio, and can listen from there. Without an audiobook
 * it is a plain e-book reader.
 *
 * The page either stands between the bars, or fills the screen and shows the bars after a tap in the middle. Taps on
 * the sides and swipes turn pages, the slider goes through the whole book, a long press on a word looks it up.
 *
 * Nothing jumps by itself, and the listening position only changes through "Listen from here".
 */
internal class ReaderScreen(
    host: Shell,
    private val key: String,
    private val itemId: String?,
    /** Start by following the audio. */
    private val follow: Boolean = false,
    /** The audio was just asked to start here, but may still be loading. */
    startAt: Double? = null,
) : Screen(host), Reach {
    override val showsMini = false
    override val route = "reader $key ${itemId.orEmpty()}"
    override val ground: Int get() = colors.background

    private val store: ReadStore = lorecue.read
    private val look = store.look
    private var text: ReadBook? = null
    private var pace: ReadPace? = null
    private var lore: Lore? = null
    private var language = ""

    /** After a long break: the offer "Where was I?". */
    private var recap = false
    private var colors = PageColors.of(ctx, look.page)
    private var failed = false

    /** The pages in the current look; null while they are being worked out. */
    private var pages: ReaderPages? = null
    private var pending: PageStyle? = null

    @Volatile
    private var generation = 0
    private var pageIndex = 0
    private var pageShownAt = 0L

    /** The page follows playback. Ends as soon as somebody turns a page. */
    private var following = false
    private var active = -1
    private var imageHoldUntil = 0L
    private var readSentence = 0

    /** The last page was read and turned over, so the whole book is known. */
    private var finished = false
    private var marks: Set<Int> = emptySet()

    private var barsShown = true
    private var barsShownAt = 0L
    private var sheetOpen = false

    /** The page under the finger while the slider is dragged, otherwise -1. */
    private var preview = -1

    /** The way back before the last jump and how far the book was really read. Stored with the reading position. */
    private var jump = ReadJump.NONE
        set(value) {
            if (field == value) return
            field = value
            store.setJump(key, value)
        }

    /** The audio time the player is still on its way to, and how long to wait for it. -1 without. */
    private var awaited = startAt ?: -1.0
    private var awaitedUntil = System.currentTimeMillis() + AWAIT_MS

    /** Everything on the phone belonged to this account when the page was opened. */
    private val opened = store.generation

    /** The page was left. A text that arrives after that is released at once. */
    @Volatile
    private var closed = false

    private val images = object : LruCache<Int, Bitmap>(IMAGE_CACHE_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val imagesLoading = HashSet<Int>()
    private val imagesFailed = HashSet<Int>()
    private val imageLoader = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply { allowCoreThreadTimeOut(true) }

    // ---- Views. The bars take the colours of the page, see [tint] ----

    private val title = ctx.text(type = Type.LABEL_MEDIUM, lines = 1)
    private val info = ctx.text(type = Type.SMALL, lines = 1).apply { gravity = Gravity.CENTER }
    private val hint = ctx.text(type = Type.BODY).apply { gravity = Gravity.CENTER }
    private val toggle = ctx.iconButton(R.drawable.ic_play, s(R.string.play)) { itemId?.let { host.player.toggle(it) } }
    private val hereButton = ctx.button(s(R.string.listen_from_here), Kind.TEXT) { listenFromHere(readSentence) }
    private val toAudio = ctx.button(s(R.string.go_to_audio), Kind.TEXT) { followAudio() }
    private val state = ctx.text(type = Type.LABEL)
    private val controls = ctx.row {
        add(toggle, ctx.dp(TOUCH), ctx.dp(TOUCH))
        add(state, 0, WRAP, weight = 1f, start = 8)
        add(hereButton, WRAP)
        add(toAudio, WRAP)
    }
    private val pageView = PageView(ctx)
    private val pageFrame = FrameLayout(ctx).apply { addView(pageView, MATCH, MATCH) }
    private var fitScale = 1f
    private var fitShift = 0f

    private val slider = BookSlider(ctx).apply {
        contentDescription = s(R.string.position_in_book)
        onPreview = { page ->
            preview = page
            barsShownAt = System.currentTimeMillis()
            renderBars()
        }
        onCommit = { page ->
            preview = -1
            goToPage(page)
        }
        onCancel = {
            preview = -1
            renderBars()
        }
    }
    private val backButton = ctx.button("", Kind.TEXT) { goBack() }
    private val recapBox = ctx.recapRow({ host.open(RecapScreen(host, key, title.text.toString(), this)) }) {
        store.closeRecap(key)
        recap = false
        renderBars()
    }

    /** The footer of a full page: the chapter, and how far the book is. A tap changes what it says. */
    private val footLeft = ctx.text(type = Type.SMALL, lines = 1)
    private val footRight = ctx.text(type = Type.SMALL, lines = 1)
    private val footer = ctx.row {
        add(footLeft, 0, WRAP, weight = 1f, end = 12)
        add(footRight, WRAP)
    }

    private val backIcon = ctx.iconButton(R.drawable.ic_back, s(R.string.back)) { host.onBack() }
    private val storyIcon = ctx.iconButton(R.drawable.ic_story, s(R.string.story_so_far)) { openLore(LoreScreen.STORY) }
        .apply { visibility = View.GONE }
    private val bookmarkIcon = ctx.iconButton(R.drawable.ic_bookmark, s(R.string.bookmark_set)) { toggleBookmark(shownSentence()) }
    private val lookIcon = ctx.iconButton(R.drawable.ic_text, s(R.string.look)) { showSettings() }
    private val moreIcon: ImageButton = ctx.iconButton(R.drawable.ic_more, s(R.string.more)) { openMenu() }
    private val topLine = View(ctx)
    private val bottomLine = View(ctx)

    private val topBar = ctx.column {
        isClickable = true
        add(ctx.row {
            setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
            add(backIcon, ctx.dp(TOUCH), ctx.dp(TOUCH))
            add(title, 0, WRAP, weight = 1f, start = 4)
            for (icon in listOf(storyIcon, bookmarkIcon, lookIcon, moreIcon)) add(icon, ctx.dp(TOUCH), ctx.dp(TOUCH))
        })
        add(topLine, MATCH, ctx.dp(1))
    }

    private val bottomBar = ctx.column {
        isClickable = true
        add(bottomLine, MATCH, ctx.dp(1))
        add(ctx.column {
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(6))
            add(recapBox, bottom = 6)
            add(info)
            add(slider)
            add(backButton, WRAP)
            add(controls)
        })
    }

    private val settings = ReaderSettings(ctx, look, onChange = { applyLook() }, onPickFont = { pickFont() }, onClose = { closeSettings() })
    private val sheet = FrameLayout(ctx).apply {
        visibility = View.GONE
        addView(settings.view, MATCH, WRAP)
    }

    override val view: View = FrameLayout(ctx).apply {
        keepScreenOn = true
        addView(pageFrame, MATCH, MATCH)
        hint.pad(32, 40)
        addView(hint, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        addView(footer, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        addView(topBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        addView(bottomBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        addView(sheet, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
    }

    private val audio get() = itemId != null && text?.timed == true
    private val service get() = host.player.service?.takeIf { it.book?.id == itemId }
    private fun heardTime(): Double = service?.position() ?: itemId?.let { lorecue.db.progress(it)?.time } ?: 0.0

    /** The sentence the page stands at: the spoken one while following, otherwise the reading position. */
    private fun shownSentence(): Int = if (following && active >= 0) active else readSentence

    init {
        pageView.onResize = {
            repaginate()
            fitPage(false)
        }
        pageView.imageOf = { image(it) }
        val resized = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                if (look.fullPage) fitPage(false) else repaginate()
            }
        }
        topBar.addOnLayoutChangeListener(resized)
        bottomBar.addOnLayoutChangeListener(resized)
        for (view in listOf(footLeft, footRight, info)) view.setOnClickListener { nextProgress() }
        listenToTouches()
    }

    // The page itself is used with swipes and taps. The buttons in the bars stay reachable for accessibility services
    @SuppressLint("ClickableViewAccessibility")
    private fun listenToTouches() {
        val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val x = e.x / pageView.width.coerceAtLeast(1)
                when {
                    sheetOpen -> closeSettings()
                    !look.fullPage -> turn(if (x < 0.3f) -1 else 1)
                    barsShown -> setBars(false)
                    x < SIDE -> turn(-1)
                    x > 1 - SIDE -> turn(1)
                    else -> setBars(true)
                }
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (sheetOpen || abs(velocityX) < abs(velocityY) * 1.2f || abs(velocityX) < ctx.dp(250)) return false
                turn(if (velocityX < 0) 1 else -1)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (sheetOpen) return
                val image = pageView.imageAt(e.x, e.y)
                if (image != null) showImage(image) else pageView.sentenceAt(e.x, e.y)?.let { sentenceMenu(it, pageView.wordAt(e.x, e.y)) }
            }
        })
        // Otherwise every second tap is swallowed as a double tap when somebody turns pages quickly
        gestures.setOnDoubleTapListener(null)
        pageView.setOnTouchListener { _, e -> gestures.onTouchEvent(e) }
    }

    override fun onShow() {
        imagesFailed.clear()
        applyLook()
        title.text = itemId?.let { lorecue.db.book(it)?.title } ?: store.entry(key)?.title.orEmpty()
        if (text == null) {
            // A thread of its own, so that requests that hang elsewhere do not hold up a text that is on the phone
            Thread({
                val loaded = store.open(key, holder = this)
                if (closed) store.close(this)
                val counted = loaded?.let { ReadPace(it) }
                val known = if (loaded != null) store.loreLocal(key) else null
                host.post {
                    if (closed) return@post
                    text = loaded
                    pace = counted
                    failed = loaded == null
                    if (loaded != null) {
                        lore = known
                        language = known?.language.orEmpty()
                        start(loaded)
                    }
                    renderBars()
                }
                // Only now: newer knowledge may have to be fetched, and the text should not wait for that
                if (loaded != null && !store.loreCurrent(key)) {
                    val fresh = store.lore(key)?.takeIf { it.fits(loaded) }
                    if (fresh != null) host.post { lore = fresh; renderBars() }
                }
            }, "lorecue-reader").start()
        }
        renderBars()
    }

    override fun onHide() {
        setBrightness(-1)
        // Every page notes the position without waiting for the storage. Here it shows whether that arrived
        lorecue.io.execute { if (!store.flush()) host.post { host.toast(R.string.reading_not_saved) } }
        lorecue.backupSoon()
    }

    override fun onClose() {
        // Signed out in the meantime: there is nothing left the position would belong to. And turning the phone is no
        // turning of the last page
        if (!host.gone && !following && !finished && lastPage() && pageIndex > 0 && !jump.hides(readSentence) && opened == store.generation && store.entry(key) != null) finish()
        closed = true
        generation++
        store.close(this)
    }

    override fun onBack(): Boolean {
        if (!sheetOpen) return false
        closeSettings()
        return true
    }

    /** Where the page stands when it opens: at the audio while it plays, otherwise at whatever was used last. */
    private fun start(t: ReadBook) {
        if (title.text.isEmpty()) title.text = t.title
        marks = store.bookmarks(key).map { it.sentence }.toSet()
        pageView.bookmarks = marks
        val mark = store.position(key)
        val ahead = if (audio) ReadState.readAhead(t, mark, itemId?.let { lorecue.db.progress(it) }) else null
        val playing = service?.wantsToPlay == true
        readSentence = (mark?.sentence ?: 0).coerceIn(0, (t.sentences.size - 1).coerceAtLeast(0))
        following = audio && (follow || playing || (ahead == null && (mark == null || heardTime() > 5)))
        val at = if (awaited >= 0) awaited else heardTime()
        if (audio) active = if (following) t.nearestSentence(at) else t.sentenceAt(at)
        pageView.active = active
        pageView.dimOthers = following
        // Whoever listened on after a jump is at the listening position, the way back is void
        jump = if (following) ReadJump.NONE else store.jump(key)
        recap = !playing && !follow && t.sentences.isNotEmpty() && store.entry(key)?.let { lorecue.recapDue(it) } == true
        setBars(!look.fullPage || (audio && !playing) || recap)
        if (look.fullPage && !look.fullPageHintShown) {
            look.fullPageHintShown = true
            host.toast(R.string.full_page_hint)
        }
        repaginate()
        finished = (mark?.sentence ?: 0) >= t.sentences.size
        onTick()
    }

    // ---- Bars ----

    private fun setBars(shown: Boolean) {
        barsShown = shown
        if (shown) barsShownAt = System.currentTimeMillis()
        updateChrome()
    }

    private fun updateChrome() {
        val full = look.fullPage
        val bars = !full || (barsShown && !sheetOpen)
        // Invisible instead of gone, so that their height is known before they appear
        topBar.visibility = if (bars) View.VISIBLE else View.INVISIBLE
        bottomBar.visibility = if (bars) View.VISIBLE else View.INVISIBLE
        footer.visibility = if (full && !bars && !sheetOpen) View.VISIBLE else View.INVISIBLE
        fitPage()
    }

    /** With a full page the bars cover no text: while they are visible the page stands between them, a little smaller. */
    private fun fitPage(animated: Boolean = true) {
        val height = pageFrame.height
        val shrink = look.fullPage && barsShown && !sheetOpen && height > 0 && topBar.height > 0
        val scale = if (shrink) ((height - topBar.height - bottomBar.height).toFloat() / height).coerceIn(0.4f, 1f) else 1f
        val shift = if (shrink) topBar.height.toFloat() else 0f
        pageFrame.pivotX = pageFrame.width / 2f
        pageFrame.pivotY = 0f
        if (scale == fitScale && shift == fitShift) return
        fitScale = scale
        fitShift = shift
        pageFrame.animate().cancel()
        if (animated && pageFrame.isLaidOut) {
            pageFrame.animate().scaleX(scale).scaleY(scale).translationY(shift).setDuration(150).start()
        } else {
            pageFrame.scaleX = scale
            pageFrame.scaleY = scale
            pageFrame.translationY = shift
        }
    }

    internal fun showSettings(tab: Int = 0) {
        sheetOpen = true
        settings.show(tab)
        sheet.visibility = View.VISIBLE
        updateChrome()
    }

    private fun closeSettings() {
        if (!sheetOpen) return
        sheetOpen = false
        sheet.visibility = View.GONE
        updateChrome()
    }

    // ---- Pages ----

    private fun style(): PageStyle? {
        // Lines longer than about 75 characters are hard to read, so wide screens get wider margins
        val font = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, look.fontSp.toFloat(), ctx.resources.displayMetrics)
        pageView.padX = maxOf(ctx.dp(look.margin), ((pageView.width - font * WIDEST_LINE) / 2).toInt())
        if (look.fullPage) {
            pageView.padTop = ctx.dp(18)
            pageView.padBottom = ctx.dp(36)
        } else {
            if (topBar.height == 0 || bottomBar.height == 0) return null
            pageView.padTop = topBar.height + ctx.dp(16)
            pageView.padBottom = bottomBar.height + ctx.dp(10)
        }
        if (pageView.textWidth <= 0 || pageView.textHeight <= 0) return null
        val face = ReaderFonts.face(ctx, look)
        return PageStyle(
            width = pageView.textWidth,
            height = pageView.textHeight,
            fontPx = font,
            spacing = look.spacing,
            face = face.body,
            headFace = face.head,
            stroke = face.stroke,
            justify = look.justify,
            hyphens = look.hyphens,
            indent = look.indent,
            gapPx = if (look.indent) 0 else (font * 0.55f).toInt(),
            indentPx = (font * 1.3f).toInt(),
            headTopPx = ctx.dp(20),
            headBottomPx = ctx.dp(18),
            italic = face.italic,
            bold = face.bold,
            boldItalic = face.boldItalic,
            density = ctx.resources.displayMetrics.density,
            locale = if (language.isEmpty()) Locale.ENGLISH else Locale.forLanguageTag(language),
        )
    }

    /** Works out the pages again if the size or the look has changed. The shown sentence stays. */
    private fun repaginate() {
        val t = text ?: return
        val style = style() ?: return
        if (pending == style) return
        if (pages?.style == style) {
            // Back to the look on screen, so the work for the other one is no longer needed
            if (pending != null) {
                generation++
                pending = null
            }
            return
        }
        pending = style
        val mine = ++generation
        Thread({
            val result = try {
                ReaderPages(t, style) { mine == generation }
            } catch (_: CancellationException) {
                null
            }
            host.post {
                if (mine != generation || result == null) return@post
                pending = null
                pages = result
                pageView.pages = result
                slider.max = result.count - 1
                slider.ticks = if (t.sentences.isEmpty()) IntArray(0) else t.chapters.map { c ->
                    result.pageOf(t.firstSentence(c.paragraph.coerceIn(0, t.paragraphs - 1)).coerceAtMost(t.sentences.lastIndex))
                }.toIntArray()
                pageIndex = -1
                showPage(result.pageOf(shownSentence()))
            }
        }, "lorecue-pages").start()
    }

    private fun showPage(index: Int, direction: Int = 0) {
        val p = pages ?: return
        val to = index.coerceIn(0, p.count - 1)
        if (to != pageIndex) {
            pageIndex = to
            pageShownAt = System.currentTimeMillis()
            pageView.page = to
            pageView.contentDescription = spoken(p, to)
            slider.value = to
            if (direction != 0 && look.slide) {
                pageView.animate().cancel()
                pageView.translationX = direction * ctx.dp(32).toFloat()
                pageView.alpha = 0.3f
                pageView.animate().translationX(0f).alpha(1f).setDuration(140).start()
            }
        }
        renderBars()
    }

    /** The text of a page for screen readers. */
    private fun spoken(p: ReaderPages, page: Int): String {
        val t = p.book
        if (t.sentences.isEmpty() || p.imageOnly(page)) return ""
        val from = p.firstSentence(page)
        val until = if (page + 1 < p.count) p.firstSentence(page + 1) else t.sentences.size
        return (from until maxOf(until, from + 1)).joinToString(" ") { t.sentences[it] }
    }

    private fun lastPage(): Boolean = pages?.let { pageIndex == it.count - 1 } == true

    /** Stores the reading position, the first sentence of the page. The page itself does not count as read yet. */
    private fun storePosition() {
        val t = text ?: return
        finished = false
        store.setPosition(key, readSentence, t.timeFor(readSentence) ?: -1.0)
    }

    /** The last page is left for good, so the rest of the book counts as read as well. */
    private fun finish() {
        val t = text ?: return
        finished = true
        store.setPosition(key, t.sentences.size, t.timeFor(t.sentences.lastIndex) ?: -1.0)
    }

    // ---- Following the audio ----

    private fun followAudio() {
        val t = text ?: return
        imageHoldUntil = 0
        awaited = -1.0
        jump = ReadJump.NONE
        following = true
        active = t.nearestSentence(heardTime())
        pageView.active = active
        pageView.dimOthers = true
        if (active >= 0) pages?.let { showPage(it.pageOf(active)) }
        renderBars()
    }

    override fun onTick() {
        val t = text ?: return
        val wants = service?.wantsToPlay == true
        if (recap && wants) recap = false
        if (audio && !stillAwaited()) {
            val heard = heardTime()
            val now = t.sentenceAt(heard)
            // Between two sentences, or after following, the last one shown counts and not the place from the opening
            if (following && now >= 0) readSentence = now
            if (now != active) {
                active = now
                pageView.active = now
            }
            val p = pages
            if (following && now >= 0 && p != null) {
                // If the sentence runs over the end of the page, the page turns when the voice gets there
                val from = t.times[now]
                val until = t.timeAfter(now) ?: from
                val part = if (until > from) (heard + TURN_EARLY_S - from) / (until - from) else 0.0
                val to = followTo(pageIndex, p.pageOfPart(now, part), System.currentTimeMillis() < imageHoldUntil, p::imageOnly)
                if (to != pageIndex) {
                    if (p.imageOnly(to)) imageHoldUntil = System.currentTimeMillis() + IMAGE_HOLD_MS
                    showPage(to, if (to == pageIndex + 1) 1 else 0)
                }
            }
            val idle = System.currentTimeMillis() - barsShownAt > BARS_HIDE_MS && preview < 0
            if (look.fullPage && barsShown && !sheetOpen && following && idle && wants) setBars(false)
        }
        renderBars()
    }

    // ---- Reading ----

    /** One page forward or back. The first sentence of the new page is the reading position. */
    private fun turn(direction: Int) {
        val p = pages ?: return
        val to = pageIndex + direction
        if (to == p.count && !finished && !following) {
            jump = jump.turned()
            finish()
            host.toast(R.string.end_of_book)
            renderBars()
        }
        if (to !in 0 until p.count) return
        recap = false
        awaited = -1.0
        // The time spent on the page teaches the app how fast somebody reads
        if (direction == 1 && !following) {
            val words = pace?.words(p.firstSentence(pageIndex), p.firstSentence(to)) ?: 0
            look.wordsPerMinute = ReadPace.learned(look.wordsPerMinute, words, (System.currentTimeMillis() - pageShownAt) / 1000.0)
        }
        following = false
        pageView.dimOthers = false
        // Whoever reads on after a jump has no use for the way back. Turning back does not mean that
        if (direction == 1) jump = jump.turned()
        if (look.fullPage && barsShown) setBars(false)
        showPage(to, direction)
        readSentence = p.firstSentence(to)
        storePosition()
        renderBars()
    }

    private fun listenFromHere(sentence: Int) {
        val t = text ?: return
        val id = itemId ?: return
        val time = t.timeFor(sentence) ?: return
        host.player.playBook(id, time, Note.FROM_TEXT)
        lorecue.sync.request(SyncReason.SEEK)
        jump = ReadJump.NONE
        awaited = time
        awaitedUntil = System.currentTimeMillis() + AWAIT_MS
        active = sentence
        pageView.active = sentence
        following = true
        readSentence = sentence
        pageView.dimOthers = true
        barsShownAt = System.currentTimeMillis()
        renderBars()
    }

    /**
     * Is the player still on its way to the chosen place? While it loads the book, the listening position is the old
     * one. If it does not get there, the reading position stays where it is.
     */
    private fun stillAwaited(): Boolean {
        if (awaited < 0) return false
        if (abs(heardTime() - awaited) > AWAIT_NEAR_S) {
            if (System.currentTimeMillis() < awaitedUntil) return true
            if (service == null) {
                following = false
                pageView.dimOthers = false
            }
        }
        awaited = -1.0
        return false
    }

    /** Remembers the shown place, so that a jump can be undone. */
    private fun remember() {
        recap = false
        awaited = -1.0
        jump = jump.jumped(shownSentence())
    }

    private fun goToPage(page: Int) {
        val p = pages
        if (p == null || page == pageIndex) {
            renderBars()
            return
        }
        remember()
        following = false
        pageView.dimOthers = false
        showPage(page)
        readSentence = p.firstSentence(pageIndex)
        storePosition()
        renderBars()
    }

    /** Back to the place before the last jump. The same button then leads here again. */
    private fun goBack() {
        if (jump.open) jumpTo(jump.back)
    }

    private fun jumpTo(sentence: Int) {
        remember()
        following = false
        pageView.dimOthers = false
        readSentence = sentence
        pages?.let { showPage(it.pageOf(sentence)) }
        storePosition()
        renderBars()
    }

    // ---- What the bars say ----

    private fun nextProgress() {
        look.progress = PROGRESS[(PROGRESS.indexOf(look.progress) + 1).mod(PROGRESS.size)]
        renderBars()
    }

    /** The chosen kind of progress at the shown place, null for "off". */
    private fun progressText(t: ReadBook, p: ReaderPages?, shown: Int): String? {
        val counted = pace ?: return null
        fun left(until: Int): String = ReadPace.left(
            (if (audio && following) counted.listeningSeconds(heardTime(), until, service?.speed ?: 1f) else null)
                ?: counted.readingSeconds(shown, until, look.wordsPerMinute),
        )
        return when (look.progress) {
            "page" -> p?.let { s(R.string.page_of, pageIndex + 1, it.count) }
            "chapter" -> p?.let {
                val left = (it.pageOf((counted.chapterEnd(shown) - 1).coerceAtLeast(0)) - pageIndex).coerceAtLeast(0)
                if (left == 0) s(R.string.last_page_of_chapter) else n(R.plurals.pages_left_in_chapter, left)
            }
            "time_chapter" -> s(R.string.time_left_in_chapter, left(counted.chapterEnd(shown)))
            "time_book" -> s(R.string.time_left_in_book, left(t.sentences.size))
            "percent" -> "${t.percent(shown)}%"
            else -> null
        }
    }

    private fun renderBars() {
        val t = text
        val p = pages
        hint.visibility = if (t == null || p == null) View.VISIBLE else View.GONE
        controls.visibility = if (audio) View.VISIBLE else View.GONE
        storyIcon.visibility = if (lore != null && !ctx.tight) View.VISIBLE else View.GONE
        bookmarkIcon.visibility = if (p != null) View.VISIBLE else View.INVISIBLE
        moreIcon.visibility = if (t != null) View.VISIBLE else View.INVISIBLE
        if (t == null || p == null) {
            hint.text = s(if (failed) R.string.text_failed else R.string.loading)
            slider.visibility = View.GONE
            backButton.visibility = View.GONE
            recapBox.visibility = View.GONE
            for (view in listOf(info, footLeft, footRight)) view.text = ""
            if (t == null) return
        }
        slider.visibility = if (p != null && p.count > 1) View.VISIBLE else View.GONE
        backButton.visibility = if (p != null && jump.open) View.VISIBLE else View.GONE
        if (p != null && jump.open) backButton.text = s(R.string.back_to_page, p.pageOf(jump.back.coerceAtMost(t.sentences.lastIndex)) + 1)
        recapBox.visibility = if (recap) View.VISIBLE else View.GONE
        val shown = shownSentence()
        val chapter = t.chapterTitle(shown)
        val progress = progressText(t, p, shown)
        val clock = if (look.clock) ctx.clock(System.currentTimeMillis()) else null
        info.text = if (preview >= 0 && p != null) {
            // While dragging it says where the jump would go
            val target = p.firstSentence(preview.coerceIn(0, p.count - 1))
            listOfNotNull(t.chapterTitle(target), s(R.string.page_of, preview + 1, p.count)).joinToString(SEPARATOR)
        } else listOfNotNull(chapter, progress, clock).joinToString(SEPARATOR)
        footLeft.text = chapter.orEmpty()
        footRight.text = listOfNotNull(progress, clock).joinToString(SEPARATOR)
        val wants = service?.wantsToPlay == true
        toggle.showsPlaying(wants)
        val apart = audio && !following
        hereButton.visibility = if (apart) View.VISIBLE else View.GONE
        toAudio.visibility = if (apart) View.VISIBLE else View.GONE
        state.visibility = if (apart) View.INVISIBLE else View.VISIBLE
        state.text = if (audio && following) s(if (wants) R.string.following else R.string.at_audio, TimeText.clock(heardTime())) else ""
        val marked = shown in marks
        if (bookmarkIcon.tag != marked) {
            bookmarkIcon.tag = marked
            bookmarkIcon.setImageResource(if (marked) R.drawable.ic_bookmark_on else R.drawable.ic_bookmark)
            bookmarkIcon.contentDescription = s(if (marked) R.string.bookmark_remove else R.string.bookmark_set)
        }
    }

    // ---- Menu ----

    private fun openMenu() {
        val t = text ?: return
        val menu = PopupMenu(ctx, moreIcon, Gravity.END)
        val entries = ArrayList<Pair<Int, () -> Unit>>()
        entries += R.string.contents to { contents(t) }
        entries += R.string.bookmarks to { bookmarks(t) }
        entries += R.string.search_text to { host.open(FindScreen(host, t, { searchLimit(t) }, ::describe) { jumpTo(it) }) }
        if (lore != null) {
            entries += R.string.story_so_far to { openLore(LoreScreen.STORY) }
            entries += R.string.characters to { openLore(LoreScreen.PEOPLE) }
            entries += R.string.places_and_terms to { openLore(LoreScreen.TOPICS) }
        }
        if (t.sentences.isNotEmpty()) entries += R.string.where_was_i to { host.open(RecapScreen(host, key, title.text.toString(), this)) }
        if (lorecue.prefs.canAsk) entries += R.string.ask to { host.open(AskScreen(host, key, title.text.toString(), this)) }
        entries.forEachIndexed { i, e -> menu.menu.add(0, i, i, e.first) }
        menu.setOnMenuItemClickListener {
            entries[it.itemId].second()
            true
        }
        menu.show()
    }

    private fun openLore(tab: Int) = host.open(LoreScreen(host, key, title.text.toString(), this, tab))

    /** Long press on a sentence: look up the word under the finger, listen from there, or set a bookmark. */
    private fun sentenceMenu(sentence: Int, word: String? = null) {
        val t = text ?: return
        val entries = ArrayList<Pair<String, () -> Unit>>()
        if (word != null) {
            val known = lore
            val knowledge = Knowledge(lorecue, key, title.text.toString(), t, known, this)
            if (known != null && known.find(word, knowledge.until).size > 0) {
                entries += s(R.string.who_is, word) to { FoundScreen.open(host, knowledge, word) }
            }
            val found = chapterPassages(t, word, sentence)
            if (found.isNotEmpty()) entries += ctx.resources.getQuantityString(R.plurals.earlier_in_chapter, found.size, found.size, word) to {
                host.open(ListScreen(host, word, found.map { describe(it) to { jumpTo(it) } }))
            }
        }
        if (audio) entries += s(R.string.listen_from_here) to { listenFromHere(sentence) }
        entries += s(if (sentence in marks) R.string.bookmark_remove else R.string.bookmark_set) to { toggleBookmark(sentence) }
        entries += s(R.string.share_sentence) to { share(t.sentences[sentence]) }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(t.sentences[sentence].let { if (it.length > 70) it.take(70).substringBeforeLast(' ') + "\u2026" else it })
            .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries[i].second() }
            .show()
    }

    private fun share(sentence: String) {
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, sentence)
        runCatching { ctx.startActivity(android.content.Intent.createChooser(send, null)) }
    }

    /**
     * Where [word] was mentioned in the current chapter, only before the tapped sentence. After a jump ahead there is
     * nothing, because the chapter there has not been read.
     */
    private fun chapterPassages(t: ReadBook, word: String, sentence: Int): List<Int> {
        if (jump.hides(shownSentence())) return emptyList()
        val start = lore?.chapterStart(sentence) ?: t.chapterAt(t.paragraphOf(sentence))?.let { t.firstSentence(it.paragraph) } ?: 0
        return Lore.passages(t, word, start, sentence)
    }

    /**
     * How far the book is known: up to the first sentence of the page or the spoken one, and everything once the last
     * page was turned over or the audio is over. Whoever just jumped ahead and still has the way back only gets what was
     * known before, see [ReadJump].
     */
    override fun until(text: ReadBook): Int {
        val shown = shownSentence()
        return when {
            jump.hides(shown) -> jump.limit
            following && active >= 0 -> maxOf(shown, text.readUntil(heardTime()))
            finished && lastPage() -> text.sentences.size
            else -> shown
        }
    }

    private fun toggleBookmark(sentence: Int) {
        val set = store.toggleBookmark(key, sentence)
        marks = store.bookmarks(key).map { it.sentence }.toSet()
        pageView.bookmarks = marks
        // Waiting for the storage must not hold up turning pages
        Thread({
            val kept = store.flush()
            host.post { host.toast(if (!kept) R.string.reading_not_saved else if (set) R.string.bookmark_is_set else R.string.bookmark_is_removed) }
        }, "lorecue-reader").start()
        renderBars()
    }

    private fun contents(t: ReadBook) {
        val now = t.chapters.indexOf(t.chapterAt(t.paragraphOf(shownSentence())))
        host.open(ListScreen(host, s(R.string.contents), t.chapters.map { c ->
            val sentence = t.firstSentence(c.paragraph.coerceIn(0, t.paragraphs - 1)).coerceAtMost(t.sentences.lastIndex)
            ListScreen.Entry(c.title, "", pages?.let { "${it.pageOf(sentence) + 1}" }.orEmpty()) to { jumpTo(sentence) }
        }, now, s(R.string.contents_none)))
    }

    private fun bookmarks(t: ReadBook) {
        val list = store.bookmarks(key).filter { it.sentence in t.sentences.indices }
        host.open(ListScreen(host, s(R.string.bookmarks), list.map { describe(it.sentence) to { jumpTo(it.sentence) } }, empty = s(R.string.bookmarks_none)))
    }

    /** A place in the text for lists: the sentence, below it chapter and page. */
    private fun describe(sentence: Int): ListScreen.Entry {
        val t = text ?: return ListScreen.Entry("")
        val page = pages?.let { s(R.string.page_number, it.pageOf(sentence) + 1) }
        return ListScreen.Entry(t.sentences[sentence].let { if (it.length > 140) it.take(140).substringBeforeLast(' ') + "\u2026" else it }, listOfNotNull(t.chapterTitle(sentence), page).joinToString(SEPARATOR))
    }

    /** The search ends where the knowledge does, plus the rest of the open page. */
    private fun searchLimit(t: ReadBook): Int {
        val known = until(t)
        val p = pages ?: return known
        if (jump.hides(shownSentence())) return known
        return maxOf(known, if (pageIndex + 1 < p.count) p.firstSentence(pageIndex + 1) else t.sentences.size)
    }

    // ---- Images ----

    /** The image with this number once it is loaded. If it is missing it is fetched and the page drawn again. */
    private fun image(index: Int): Bitmap? {
        images.get(index)?.let { return it }
        if (index in imagesLoading || index in imagesFailed) return null
        imagesLoading += index
        imageLoader.execute {
            val bitmap = store.image(key, index)?.let { decode(it, PAGE_IMAGE_PX) }
            host.post {
                imagesLoading -= index
                if (bitmap == null) imagesFailed += index else {
                    images.put(index, bitmap)
                    pageView.invalidate()
                }
            }
        }
        return null
    }

    /** Reads an image as large as it is needed, with at most [maxPx] on the long side. */
    private fun decode(file: File, maxPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxPx || bounds.outHeight / sample > maxPx) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        // A file that is no image is fetched again next time
        if (bitmap == null) file.delete()
        return bitmap
    }

    private fun showImage(index: Int) = imageLoader.execute {
        val bitmap = store.image(key, index)?.let { decode(it, VIEW_IMAGE_PX) }
        host.post {
            // The page was left while the image was loading
            if (closed || !host.isCurrent(this)) return@post
            if (bitmap != null) ZoomImageView.show(ctx, bitmap) else host.toast(R.string.image_failed)
        }
    }

    // ---- Look ----

    /** Applies the settings. The pages are only worked out again if line breaks change. */
    private fun applyLook() {
        colors = PageColors.of(ctx, look.page)
        pageView.colors = colors
        pageView.markStyle = look.mark
        tint()
        if (host.isCurrent(this)) host.updateGround()
        footer.setPadding(ctx.dp(look.margin), ctx.dp(4), ctx.dp(look.margin), ctx.dp(10))
        setBrightness(look.brightness)
        if (!look.fullPage) barsShown = true
        updateChrome()
        repaginate()
        renderBars()
    }

    private fun tint() {
        val quiet = blend(colors.text, colors.background, 0.7f)
        val thin = blend(colors.text, colors.background, 0.14f)
        view.setBackgroundColor(colors.background)
        for (bar in listOf(topBar, bottomBar)) bar.setBackgroundColor(colors.background)
        for (line in listOf(topLine, bottomLine)) line.setBackgroundColor(thin)
        for (icon in listOf(backIcon, storyIcon, bookmarkIcon, lookIcon, moreIcon, toggle)) icon.setColorFilter(colors.text)
        for (view in listOf(info, footLeft, footRight, hint, state)) view.setTextColor(quiet)
        title.setTextColor(colors.text)
        for (button in listOf(hereButton, toAudio, backButton)) {
            button.setTextColor(colors.accent)
            button.rippleColor = ColorStateList.valueOf((colors.accent and 0xFFFFFF) or 0x1F000000)
        }
        slider.colors(blend(colors.text, colors.background, 0.18f), colors.accent, blend(colors.text, colors.background, 0.5f))
    }

    private fun blend(a: Int, b: Int, share: Float): Int {
        fun mix(x: Int, y: Int) = (x * share + y * (1 - share)).toInt()
        return Color.rgb(mix(Color.red(a), Color.red(b)), mix(Color.green(a), Color.green(b)), mix(Color.blue(a), Color.blue(b)))
    }

    /** Brightness of the screen for the reader only, 1 to 100; -1 gives it back to the phone. */
    private fun setBrightness(value: Int) {
        val window = (ctx as? Activity)?.window ?: return
        val wanted = if (value < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else (value / 100f).coerceIn(0.01f, 1f)
        if (window.attributes.screenBrightness != wanted) window.attributes = window.attributes.apply { screenBrightness = wanted }
    }

    /** Lets the user choose a font file and uses it. */
    private fun pickFont() {
        val activity = ctx as? ComponentActivity ?: return
        var launcher: ActivityResultLauncher<Array<String>>? = null
        launcher = activity.activityResultRegistry.register("lorecue-font", ActivityResultContracts.OpenDocument()) { uri ->
            launcher?.unregister()
            if (uri == null) return@register
            host.background({ ReaderFonts.import(ctx, look, uri) }) { problem ->
                if (problem != null) host.toast(problem)
                if (sheetOpen) settings.rebuild()
                applyLook()
            }
        }
        launcher.launch(arrayOf("*/*"))
    }

    private companion object {
        /** While following, pages turn this much earlier so that the eye does not have to wait. */
        const val TURN_EARLY_S = 0.4

        /** Share of the width on both sides where a tap turns the page. In between it shows the bars. */
        const val SIDE = 0.28f

        /** After this time the bars leave a full page while it follows playback. */
        const val BARS_HIDE_MS = 4000L

        /** So long a page with only an image stays while following. */
        const val IMAGE_HOLD_MS = 3500L
        val PROGRESS = listOf("page", "chapter", "time_chapter", "time_book", "percent", "off")

        /** So long the page waits for a player that may have to load the book first. */
        const val AWAIT_MS = 8000L

        /** This close to the chosen place the player has arrived. */
        const val AWAIT_NEAR_S = 5.0

        /** Longest line in multiples of the text size. */
        const val WIDEST_LINE = 34

        const val PAGE_IMAGE_PX = 1600
        const val VIEW_IMAGE_PX = 4096
        const val IMAGE_CACHE_BYTES = 48 * 1024 * 1024
    }
}
