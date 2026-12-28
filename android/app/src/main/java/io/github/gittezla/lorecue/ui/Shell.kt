package io.github.gittezla.lorecue.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.database.sqlite.SQLiteException
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Backup
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.BookTimeline
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.core.SyncEvent
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.sync.SyncReason

/** One page of the app. */
internal abstract class Screen(val host: Shell) {
    val ctx: Context = host.context
    val lorecue: Lorecue = host.lorecue
    abstract val view: View
    open val showsMini = true

    /** Signing in and setting up: no notices here. */
    open val setup = false

    /** Restores this page after the activity was recreated, see [Shell.screenFor]. null for pages that are only a detail. */
    open val route: String? = null

    /** Colour behind the page and the system bars, null for the ground colour of the theme. */
    open val ground: Int? = null

    open fun onShow() {}
    open fun onHide() {}

    /** The page is gone for good. */
    open fun onClose() {}

    /** The back key. true if the page used it itself, for example to close a panel. */
    open fun onBack(): Boolean = false

    /** Twice a second while the page is visible. */
    open fun onTick() {}

    /** Positions, downloads or books changed. */
    open fun onDataChanged() {}
    open fun onStatusChanged() {}

    protected fun s(@StringRes id: Int, vararg args: Any): String = ctx.getString(id, *args)
    protected fun n(@PluralsRes id: Int, count: Int): String = ctx.resources.getQuantityString(id, count, count)
}

/**
 * The whole app as one view: a stack of [Screen]s, above the mini player and the notices of the sync. The activity
 * passes on [onStart], [onStop], [onDestroy] and [onBack].
 */
@SuppressLint("ViewConstructor") // Never created from a layout file
internal class Shell(context: Context, routes: List<String> = emptyList()) : FrameLayout(context) {
    val lorecue: Lorecue = Lorecue.get(context)
    val player = PlayerLink(context.applicationContext)

    private val content = FrameLayout(context)
    private val banner = context.column { setBackgroundColor(context.getColor(R.color.surface)) }
    private val miniCover = CoverView(context, centred = true)
    private val miniTitle = context.text(type = Type.LABEL_MEDIUM, lines = 1)
    private val miniInfo = context.text(type = Type.SMALL, color = R.color.ink_muted, lines = 1)
    private val miniLine = ProgressLine(context)
    private val miniToggle = context.iconButton(R.drawable.ic_play, context.getString(R.string.play)) { miniBook()?.let { player.toggle(it.id) } }
    private val mini = buildMini()

    private val stack = ArrayList<Screen>()
    private val current get() = stack.lastOrNull()
    private var started = false

    /** The activity is gone. Nothing may be shown any more, a dialog would crash the app. */
    var gone = false
        private set

    private val ticker = object : Runnable {
        override fun run() {
            current?.onTick()
            updateMini()
            postDelayed(this, 500)
        }
    }
    private val dataChanged = Runnable { current?.onDataChanged() }

    private val onStatus: () -> Unit = {
        current?.onStatusChanged()
        askForAccount()
        showNotice()
    }
    private val onEvent: (SyncEvent) -> Unit = {
        showNotice()
        postDataChanged()
    }
    private val onDownload: (String) -> Unit = { postDataChanged() }
    private val onBackup: () -> Unit = {
        showNotice()
        current?.onStatusChanged()
    }

    /** Nobody is signed in, or somebody else than the one whose data is here. The sign-in page asks how to go on. */
    fun askForAccount() {
        if ((!lorecue.hasAccount || !lorecue.sameAccount) && current?.setup != true) reset(SignInScreen(this))
    }

    init {
        addView(context.column {
            add(content, MATCH, 0, weight = 1f)
            add(banner)
            add(mini)
        }, MATCH, MATCH)
        banner.visibility = GONE
        ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        player.onChange = {
            current?.onTick()
            updateMini()
        }
        player.onError = { toast(it) }
        when {
            // Also when the app was ended in the middle of switching accounts
            !lorecue.hasAccount || !lorecue.sameAccount -> reset(SignInScreen(this))
            !lorecue.prefs.setupDone && !lorecue.hasLore -> reset(LoreServerScreen(this, first = true))
            else -> {
                stack += LibraryScreen(this)
                routes.mapNotNullTo(stack) { screenFor(it) }
                attach()
            }
        }
    }

    // ---- For the activity ----

    fun onStart() {
        if (started) return
        started = true
        lorecue.sync.uiVisible = true
        lorecue.sync.addStatusListener(onStatus)
        lorecue.sync.addEventListener(onEvent)
        lorecue.downloads.addListener(onDownload)
        lorecue.backup.listeners += onBackup
        player.connect()
        askForAccount()
        lorecue.sync.request(SyncReason.OPENED)
        current?.onShow()
        showNotice()
        post(ticker)
    }

    fun onStop() {
        if (!started) return
        started = false
        removeCallbacks(ticker)
        removeCallbacks(dataChanged)
        current?.onHide()
        lorecue.sync.uiVisible = false
        lorecue.sync.removeStatusListener(onStatus)
        lorecue.sync.removeEventListener(onEvent)
        lorecue.downloads.removeListener(onDownload)
        lorecue.backup.listeners -= onBackup
        player.release()
    }

    /** The view is not used any more. Turning the phone makes a new one that starts from [routes]. */
    fun onDestroy() {
        if (gone) return
        onStop()
        gone = true
        stack.forEach { it.onClose() }
        stack.clear()
    }

    /** The back key. false if the first page is already open. */
    fun onBack(): Boolean {
        if (current?.onBack() == true) return true
        if (stack.size <= 1) return false
        current?.onHide()
        stack.removeAt(stack.lastIndex).onClose()
        attach()
        return true
    }

    /** Tries again after the permission for the home network was given. */
    fun retry() = lorecue.sync.request(SyncReason.OPENED)

    /** The open pages for [screenFor], up to the first one that cannot be restored. */
    fun routes(): List<String> = stack.drop(1).map { it.route }.takeWhile { it != null }.filterNotNull()

    private fun screenFor(route: String): Screen? {
        val parts = route.split(' ')
        val id = parts.getOrNull(1).orEmpty()
        return when (parts[0]) {
            "book" -> BookScreen(this, id)
            "player" -> PlayerScreen(this, id)
            "reader" -> ReaderScreen(this, id, parts.getOrNull(2)?.ifEmpty { null })
            "settings" -> SettingsScreen(this)
            "stats" -> StatsScreen(this)
            else -> null
        }
    }

    // ---- For the pages ----

    fun open(screen: Screen) {
        current?.onHide()
        stack += screen
        attach()
    }

    /** Opens a page in place of the current one. */
    fun replace(screen: Screen) {
        current?.onHide()
        stack.removeLastOrNull()?.onClose()
        stack += screen
        attach()
    }

    fun reset(screen: Screen) {
        current?.onHide()
        stack.forEach { it.onClose() }
        stack.clear()
        stack += screen
        attach()
    }

    private fun attach() {
        val screen = current ?: return
        content.removeAllViews()
        content.addView(screen.view, MATCH, MATCH)
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        if (started) screen.onShow()
        showNotice()
        updateMini()
        updateGround()
    }

    /** Applies the background of the current page, also behind the system bars. */
    fun updateGround() {
        val color = current?.ground ?: context.getColor(R.color.ground)
        setBackgroundColor(color)
        val window = (context as? Activity)?.window ?: return
        val light = Color.luminance(color) > 0.4f
        WindowCompat.getInsetsController(window, this).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    fun isCurrent(screen: Screen) = current === screen

    /** Leaves [screen] if it is still open and there is a page below. */
    fun onBackFrom(screen: Screen): Boolean = isCurrent(screen) && stack.size > 1 && onBack()

    fun postDataChanged() {
        removeCallbacks(dataChanged)
        postDelayed(dataChanged, 300)
    }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun toast(@StringRes id: Int) = toast(context.getString(id))

    /** Runs [work] in the background and hands the result to the main thread, unless the activity is gone by then. */
    fun <T> background(work: () -> T, done: (T) -> Unit) = lorecue.io.execute {
        val result = work()
        lorecue.main.post { if (!gone) done(result) }
    }

    /**
     * Sets the position of a book by hand (chapter, history, undo). If the book is loaded the player jumps, otherwise
     * only the stored position changes. Either way it counts as a change on this phone and goes to the server with the
     * next sync. false if it could not be stored, the user knows about it then.
     */
    fun moveTo(itemId: String, time: Double, note: Note): Boolean {
        val s = player.service
        if (s != null && s.book?.id == itemId) {
            s.seekBook(time, note)
            if (lorecue.recorder.unwritten == itemId) {
                // The player is there and tries to store it again, but until that worked nothing is sure
                toast(R.string.play_not_saved)
                return false
            }
        } else {
            val from = lorecue.db.progress(itemId)?.time ?: 0.0
            val duration = lorecue.db.book(itemId)?.duration ?: 0.0
            try {
                lorecue.recorder.onSeek(itemId, from, time.coerceAtLeast(0.0), duration, note, loaded = false)
            } catch (_: SQLiteException) {
                // The position comes first and then the history, so perhaps only the old one is missing there
                val set = lorecue.db.progress(itemId)?.time == time.coerceAtLeast(0.0)
                toast(if (set) R.string.moved_without_history else R.string.play_not_saved)
                if (set) {
                    lorecue.sync.request(SyncReason.SEEK)
                    postDataChanged()
                }
                return false
            }
        }
        lorecue.sync.request(SyncReason.SEEK)
        postDataChanged()
        return true
    }

    // ---- Notices ----

    private fun showNotice() {
        banner.removeAllViews()
        val e = lorecue.sync.notices.lastOrNull()
        val saved = lorecue.backup.offer
        when {
            current?.setup == true || !lorecue.hasAccount -> banner.visibility = GONE
            e != null -> showSyncNotice(e)
            lorecue.api.moved -> notice("", context.getString(R.string.notice_moved), R.string.sign_in to { open(SignInScreen(this, again = true)) })
            !lorecue.api.loggedIn -> notice("", context.getString(R.string.notice_signed_out), R.string.sign_in to { open(SignInScreen(this, again = true)) })
            saved != null && current !is ReaderScreen -> notice(
                context.getString(R.string.backup_found),
                describe(saved),
                R.string.backup_ignore to { declineBackup() },
                R.string.backup_restore to { restoreBackup(saved) },
            )
            else -> banner.visibility = GONE
        }
    }

    private fun showSyncNotice(e: SyncEvent) {
        val dismiss = {
            lorecue.sync.notices.remove(e)
            showNotice()
        }
        fun server(state: ServerProgress) = {
            when (lorecue.sync.takeServer(e.itemId, state) { moveTo(e.itemId, state.time, Note.FROM_SERVER) }) {
                true -> dismiss()
                false -> toast(R.string.answer_not_saved)
                null -> Unit
            }
        }
        val actions = when (e) {
            is SyncEvent.Adopted -> listOf(R.string.undo to { if (moveTo(e.itemId, e.from, Note.UNDO)) dismiss() }, R.string.ok to dismiss)
            // No way to close this one: until somebody decides, the book is not synced
            is SyncEvent.Conflict -> listOf(R.string.notice_keep_phone to { if (lorecue.sync.keepPhone(e)) dismiss() else toast(R.string.answer_not_saved) }, R.string.notice_take_server to server(e.server))
            is SyncEvent.Deferred -> listOf(R.string.notice_jump_there to server(e.server), R.string.ok to dismiss)
            is SyncEvent.Pushed -> emptyList()
        }
        val said = lorecue.sync.describe(e)
        notice(said.title, said.text, *actions.toTypedArray())
    }

    private fun notice(title: String, text: String, vararg actions: Pair<Int, () -> Unit>) {
        banner.visibility = VISIBLE
        banner.line()
        banner.add(context.column {
            pad(EDGE, 12)
            if (title.isNotEmpty()) add(context.text(title, Type.LABEL_MEDIUM))
            add(context.text(text, Type.LABEL), top = 2)
        })
        banner.add(context.row {
            gravity = Gravity.END
            for ((label, run) in actions) add(context.button(context.getString(label), Kind.TEXT) { run() }, WRAP)
        }, end = 12, bottom = 4)
    }

    private fun describe(b: Backup): String {
        val r = context.resources
        return listOfNotNull(
            b.positions.takeIf { it > 0 }?.let { r.getQuantityString(R.plurals.backup_positions, it, it) },
            b.bookmarks.takeIf { it > 0 }?.let { r.getQuantityString(R.plurals.backup_bookmarks, it, it) },
            b.questions.takeIf { it > 0 }?.let { r.getQuantityString(R.plurals.backup_questions, it, it) },
        ).joinToString(", ")
    }

    private fun restoreBackup(saved: Backup) = background({ runCatching { lorecue.backup.restore(saved) }.isSuccess }) { done ->
        toast(if (done) R.string.backup_restored else R.string.backup_not_restored)
        postDataChanged()
    }

    /** Going on without the backup replaces it with the state of this phone, so ask first. */
    private fun declineBackup() {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.backup_ignore_title)
            .setMessage(R.string.backup_ignore_text)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.backup_ignore) { _, _ -> lorecue.io.execute { lorecue.backup.decline() } }
            .show()
    }

    // ---- Mini player ----

    private fun buildMini(): LinearLayout = context.column {
        setBackgroundColor(context.getColor(R.color.surface))
        add(miniLine)
        add(context.row {
            setPadding(context.dp(12), context.dp(8), context.dp(8), context.dp(8))
            add(miniCover, context.dp(44), context.dp(44))
            add(context.column {
                add(miniTitle)
                add(miniInfo, top = 1)
            }, 0, WRAP, weight = 1f, start = 12, end = 8)
            add(miniToggle, context.dp(TOUCH), context.dp(TOUCH))
            background = context.ripple()
            setOnClickListener { miniBook()?.let { open(PlayerScreen(this@Shell, it.id)) } }
        })
        visibility = GONE
    }

    /** The book in the player. Without one there is no mini player, the library starts with the last books anyway. */
    private fun miniBook(): Book? = player.book

    private fun updateMini() {
        val b = if (current?.showsMini == true && current?.setup != true) miniBook() else null
        if (b == null) {
            mini.visibility = GONE
            return
        }
        val s = player.service?.takeIf { it.book?.id == b.id }
        mini.visibility = VISIBLE
        miniCover.show(lorecue, b)
        miniTitle.text = b.title
        val position = s?.position() ?: lorecue.db.progress(b.id)?.time ?: 0.0
        val chapter = BookTimeline.chapterAt(b.chapters, position)?.title
        val left = context.getString(R.string.time_left, TimeText.span((b.duration - position).coerceAtLeast(0.0)))
        miniInfo.text = listOfNotNull(chapter, left).joinToString(SEPARATOR)
        miniLine.fraction = if (b.duration > 0) (position / b.duration).toFloat() else 0f
        miniToggle.showsPlaying(s?.wantsToPlay == true)
    }
}
