package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.data.ReaderLook
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A font to choose in the reader. The font the user added has no [label]. */
internal class ReaderFont(val id: String, val label: String)

/**
 * The fonts of the reader. Literata and OpenDyslexic (both OFL) are part of the app, Noto Serif and Roboto come with
 * Android, and the user can add a font file.
 *
 * Fonts with a weight axis (Literata, Roboto) bring their own weights. For the others the outline is drawn a little
 * thicker, which does not change the width of a letter but can only make them bolder, not lighter.
 */
internal object ReaderFonts {
    const val OWN = "own"
    private const val FALLBACK = "literata"

    val all = listOf(
        ReaderFont(FALLBACK, "Literata"),
        ReaderFont("serif", "Noto Serif"),
        ReaderFont("sans", "Roboto"),
        ReaderFont("dyslexic", "OpenDyslexic"),
        ReaderFont(OWN, ""),
    )

    /**
     * Fonts for text and headings, and the cuts for italic and bold passages. [stroke] is the thicker outline as a
     * share of the text size. If a font has no italic or bold cut, Android slants or thickens the letters.
     */
    class Face(
        val body: Typeface,
        val head: Typeface,
        val stroke: Float,
        val italic: Typeface = Typeface.create(body, Typeface.ITALIC),
        val bold: Typeface = Typeface.create(body, Typeface.BOLD),
        val boldItalic: Typeface = Typeface.create(body, Typeface.BOLD_ITALIC),
    )

    private val cache = HashMap<String, Face>()
    private val plain = HashMap<Int, Typeface>()

    /** Literata for titles and prose outside the reader. */
    @Synchronized
    fun literata(context: Context, weight: Int): Typeface = plain.getOrPut(weight) {
        runCatching { asset(context, "Literata.ttf", weight) }.getOrNull() ?: Typeface.SERIF
    }

    @Synchronized
    fun face(context: Context, look: ReaderLook): Face = face(context, look.font, look.weight, look.ownFontFile)

    @Synchronized
    fun face(context: Context, id: String, weight: Int, ownFile: File): Face {
        val stamp = if (id == OWN) "${ownFile.length()}/${ownFile.lastModified()}" else ""
        cache["$id/$weight/$stamp"]?.let { return it }
        val face = runCatching { build(context, id, weight, ownFile) }.getOrNull()
            ?: if (id == FALLBACK) drawn(Typeface.SERIF, weight) else face(context, FALLBACK, weight, ownFile)
        cache["$id/$weight/$stamp"] = face
        return face
    }

    private fun asset(context: Context, file: String, weight: Int): Typeface? =
        Typeface.Builder(context.assets, "fonts/$file").setFontVariationSettings("'wght' $weight").build()

    private fun drawn(base: Typeface, weight: Int) =
        Face(base, Typeface.create(base, Typeface.BOLD), ((weight - 400).coerceAtLeast(0) / 300f) * 0.035f)

    /** Bold passages still stand out from a text that is set to a strong weight. */
    private fun heavy(weight: Int) = (weight + 300).coerceIn(700, 900)

    private fun build(context: Context, id: String, weight: Int, ownFile: File): Face? = when (id) {
        "literata" -> asset(context, "Literata.ttf", weight)?.let { body ->
            Face(
                body, asset(context, "Literata.ttf", 650) ?: Typeface.create(body, Typeface.BOLD), 0f,
                italic = asset(context, "Literata-Italic.ttf", weight) ?: Typeface.create(body, Typeface.ITALIC),
                bold = asset(context, "Literata.ttf", heavy(weight)) ?: Typeface.create(body, Typeface.BOLD),
                boldItalic = asset(context, "Literata-Italic.ttf", heavy(weight)) ?: Typeface.create(body, Typeface.BOLD_ITALIC),
            )
        }
        "sans" -> Face(
            Typeface.create(Typeface.SANS_SERIF, weight, false), Typeface.create(Typeface.SANS_SERIF, 700, false), 0f,
            italic = Typeface.create(Typeface.SANS_SERIF, weight, true),
            bold = Typeface.create(Typeface.SANS_SERIF, heavy(weight), false),
            boldItalic = Typeface.create(Typeface.SANS_SERIF, heavy(weight), true),
        )
        "serif" -> drawn(Typeface.SERIF, weight)
        "dyslexic" -> drawn(Typeface.createFromAsset(context.assets, "fonts/OpenDyslexic-Regular.otf"), weight).let { base ->
            val slanted = Typeface.createFromAsset(context.assets, "fonts/OpenDyslexic-Italic.otf")
            Face(base.body, base.head, base.stroke, italic = slanted, bold = base.bold, boldItalic = Typeface.create(slanted, Typeface.BOLD))
        }
        OWN -> if (ownFile.length() == 0L) null else own(ownFile, weight)
        else -> null
    }

    private fun own(file: File, weight: Int): Face? {
        fun at(w: Int) = Typeface.Builder(file).setFontVariationSettings("'wght' $w").build()
        val base = Typeface.Builder(file).build() ?: return null
        val light = at(300)
        val strong = at(800)
        // If the weight changes the width of the letters, the font has weights of its own
        return if (light != null && strong != null && width(light) != width(strong)) Face(at(weight) ?: base, at(700) ?: strong, 0f) else drawn(base, weight)
    }

    private fun width(face: Typeface): Float = Paint().apply {
        typeface = face
        textSize = 100f
    }.measureText("Hamburgefonstiv 0123")

    /** The font a name in the list is shown in. */
    fun sample(context: Context, id: String, ownFile: File): Typeface = face(context, id, 400, ownFile).body

    /** Takes over a font file (TTF or OTF). Blocks. Returns null if it worked, otherwise the reason as a string resource. */
    fun import(context: Context, look: ReaderLook, uri: Uri): Int? {
        val target = look.ownFontFile
        val tmp = File(target.parentFile, "new.tmp")
        return try {
            target.parentFile?.mkdirs()
            val input = context.contentResolver.openInputStream(uri) ?: return R.string.font_unreadable
            var total = 0L
            input.use { from ->
                tmp.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = from.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) return R.string.font_too_large
                        to.write(buffer, 0, n)
                    }
                }
            }
            if (runCatching { Typeface.Builder(tmp).build() }.getOrNull() == null) return R.string.font_no_font
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            synchronized(this) { cache.keys.removeAll { it.startsWith("$OWN/") } }
            look.ownFontName = name(context, uri)
            look.font = OWN
            null
        } catch (_: Exception) {
            R.string.font_unreadable
        } finally {
            tmp.delete()
        }
    }

    private fun name(context: Context, uri: Uri): String {
        val shown = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty()
        return shown.substringAfterLast('/').substringBeforeLast('.').replace('_', ' ').replace('-', ' ').take(28).ifBlank { context.getString(R.string.font_own) }
    }

    private const val MAX_BYTES = 30L * 1024 * 1024
}
