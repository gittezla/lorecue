package io.github.gittezla.lorecue

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.graphics.createBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.gittezla.lorecue.data.TokenVault
import io.github.gittezla.lorecue.net.Tokens
import io.github.gittezla.lorecue.playback.PlaybackService
import io.github.gittezla.lorecue.ui.Screen
import io.github.gittezla.lorecue.ui.Shell
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.LocalDate

/** The whole app without a device: the real activity against the [DemoServer], and helpers to use and draw it. */
internal class ScreenRig(private val folder: String = "", signedIn: Boolean = true, lore: Boolean = true) : AutoCloseable {
    private val app = RuntimeEnvironment.getApplication()
    val server = DemoServer(DemoCovers(app))
    val lorecue: Lorecue
    val shell: Shell

    init {
        loadFirstPicture()
        TestKeyStore.install()
        // A new process: the app remembers its graph in a static field
        Lorecue::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val sp = app.getSharedPreferences("settings", 0).edit()
        if (signedIn) {
            TokenVault(app).save(Tokens("access", "refresh", "user-1", "sam"))
            sp.putString("userId", "user-1").putString("serverUrl", server.url).putBoolean("setupDone", true)
            if (lore) sp.putString("loreUrl", server.url)
        }
        sp.commit()
        lorecue = Lorecue.get(app)
        if (signedIn) {
            lorecue.refreshLibrary()
            for (b in server.books) if (b.hasAudio) lorecue.db.saveBook(b)
            if (lore) {
                lorecue.read.refreshList()
                lorecue.read.prefetch(DemoText.KEY)
                lorecue.read.prefetch("frankenstein")
            }
        }
        // The screens are tested without the playback service, which has its own tests
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shell = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as Shell
        settle()
    }

    /**
     * The graphics of Robolectric set themselves up with the first picture that is loaded. If two threads of the app do that
     * at the same time, one uses the JNI environment of the other and the test process aborts. So this thread goes first.
     */
    private fun loadFirstPicture() {
        val file = File.createTempFile("first", ".png")
        file.outputStream().use { createBitmap(1, 1).compress(Bitmap.CompressFormat.PNG, 100, it) }
        checkNotNull(BitmapFactory.decodeFile(file.path))
        file.delete()
    }

    /** Positions, bookmarks and listening times of somebody who is in the middle of a few books. */
    fun use() {
        val now = System.currentTimeMillis()
        val db = lorecue.db
        val books = server.books.associateBy { it.id }
        fun at(id: String, share: Double, ago: Long) = db.record(id, books.getValue(id).duration * share, books.getValue(id).duration, now - ago, null)
        at("dracula", 0.31, 2 * DAY)
        at("pride", 1.0, 20 * DAY)
        at("hound", 1.0, 40 * DAY)
        db.record(DemoText.ITEM, DemoText.times[SPOKEN] + 1.0, DemoText.DURATION, now - 60_000, null)
        lorecue.read.setPosition(DemoFrankenstein.KEY, DemoFrankenstein.start(5), -1.0, now - 3 * DAY / 2)
        lorecue.prefs.lastBookId = DemoText.ITEM
        val today = LocalDate.now()
        listOf(48, 72, 0, 95, 31, 20, 64, 0, 110, 42, 15, 0, 88, 57).forEachIndexed { i, m -> if (m > 0) db.addHeard(today.minusDays(i.toLong()).toString(), m * 60.0) }
        val days = HashMap<String, Double>()
        for (back in 1..5) {
            val month = today.minusMonths(back.toLong()).withDayOfMonth(1)
            for (d in 0 until 14 + back) days[month.plusDays(d.toLong()).toString()] = (30 + 11 * ((d + back) % 7)) * 60.0
        }
        db.saveServerDays(days)
        lorecue.prefs.statsLoadedAt = now
    }

    fun show(screen: Screen): Screen {
        shell.reset(screen)
        settle()
        return screen
    }

    fun open(make: (Shell) -> Screen): Screen = show(make(shell))

    /** Waits for background work and what it leads to on the main thread. */
    fun settle(rounds: Int = 5) = repeat(rounds) {
        Thread.sleep(60)
        shadowOf(Looper.getMainLooper()).idle()
        layOut()
    }

    fun waitFor(what: String, limitMs: Long = 8000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + limitMs
        while (!done()) {
            check(System.currentTimeMillis() < end) { "$what did not happen. On screen ${texts()}" }
            settle(1)
        }
    }

    private fun layOut() {
        val m = shell.resources.displayMetrics
        val bars = Insets.of(0, (30 * m.density).toInt(), 0, (22 * m.density).toInt())
        ViewCompat.dispatchApplyWindowInsets(shell, WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.systemBars(), bars).build())
        shell.measure(View.MeasureSpec.makeMeasureSpec(m.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(m.heightPixels, View.MeasureSpec.EXACTLY))
        shell.layout(0, 0, m.widthPixels, m.heightPixels)
    }

    /** Draws the screen, with a dialog on top if one is open, and a plain status bar. */
    fun save(name: String): File {
        settle(2)
        noScrollbars(shell)
        val bitmap = createBitmap(shell.width, shell.height)
        val canvas = Canvas(bitmap)
        shell.draw(canvas)
        val density = shell.resources.displayMetrics.density
        dialog()?.let { d ->
            canvas.drawColor(0x66000000)
            val panel = d.findViewById<View>(androidx.appcompat.R.id.parentPanel) ?: d
            val width = (shell.width - 48 * density).toInt()
            panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec((shell.height * 0.85f).toInt(), View.MeasureSpec.AT_MOST))
            panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
            val x = (shell.width - panel.width) / 2f
            val y = (shell.height - panel.height) / 2f
            canvas.drawRoundRect(RectF(x, y, x + panel.width, y + panel.height), 24 * density, 24 * density, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = shell.context.getColor(R.color.surface) })
            canvas.save()
            canvas.translate(x, y)
            panel.draw(canvas)
            canvas.restore()
        }
        statusBar(canvas, bitmap, density)
        val file = File("../build/screenshots/$folder", "$name.png").apply { parentFile?.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return file
    }

    /** Nothing fades here, so they would be on every picture. */
    private fun noScrollbars(v: View) {
        v.isVerticalScrollBarEnabled = false
        if (v is ViewGroup) for (i in 0 until v.childCount) noScrollbars(v.getChildAt(i))
    }

    private fun statusBar(canvas: Canvas, bitmap: Bitmap, density: Float) {
        val ground = bitmap.getPixel(2, 2)
        val dark = (android.graphics.Color.red(ground) + android.graphics.Color.green(ground) + android.graphics.Color.blue(ground)) < 380
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFFE2E4E3.toInt() else 0xFF2A2D2C.toInt()
            textSize = 13 * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        canvas.drawText("10:24", 22 * density, 21 * density, ink)
        val right = bitmap.width - 22 * density
        canvas.drawRoundRect(RectF(right - 20 * density, 11 * density, right, 21 * density), 2.5f * density, 2.5f * density, ink)
        canvas.drawRoundRect(RectF(bitmap.width / 2f - 54 * density, bitmap.height - 12 * density, bitmap.width / 2f + 54 * density, bitmap.height - 8 * density), 2 * density, 2 * density, ink)
    }

    // ---- Using it ----

    fun dialog(): View? = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView

    fun labels(v: View): List<TextView> = when (v) {
        is ViewGroup -> (0 until v.childCount).flatMap { labels(v.getChildAt(it)) }
        else -> listOfNotNull(v as? TextView)
    }

    fun texts(root: View = shell): List<String> = labels(root).filter { it.isShown && it.text.isNotEmpty() }.map { it.text.toString() }

    fun tap(text: String, root: View = shell) {
        var v: View? = checkNotNull(labels(root).firstOrNull { it.isShown && it.text.toString() == text }) { "\"$text\" is not among ${texts(root)}" }
        while (v != null && !v.hasOnClickListeners()) v = v.parent as? View
        checkNotNull(v) { "\"$text\" cannot be tapped" }.performClick()
        settle()
    }

    fun tapIcon(description: String, root: View = shell) {
        fun find(v: View): View? = if (v.isShown && v.contentDescription?.toString() == description) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        checkNotNull(find(root)) { "No \"$description\"" }.performClick()
        settle()
    }

    fun scrollTo(text: String, root: View = shell) {
        val target = labels(root).first { it.isShown && it.text.toString() == text }
        var v: View = target
        while (v !is ScrollView) v = v.parent as View
        val at = android.graphics.Rect()
        target.getDrawingRect(at)
        v.offsetDescendantRectToMyCoords(target, at)
        v.scrollTo(0, (at.top - 24 * shell.resources.displayMetrics.density).toInt())
        settle(1)
    }

    override fun close() {
        ShadowDialog.getLatestDialog()?.dismiss()
        shell.onStop()
        settle(1)
        server.close()
    }

    companion object {
        const val DAY = 86_400_000L

        /** At the dinner in chapter 3. Early enough in the book that the pictures give nothing away. */
        val SPOKEN = DemoText.sentence(2, "Where Utterson was liked")
    }
}
