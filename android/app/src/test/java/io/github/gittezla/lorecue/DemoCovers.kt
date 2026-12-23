package io.github.gittezla.lorecue

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import io.github.gittezla.lorecue.ui.ReaderFonts

/** Simple covers for the demo books, drawn here. A flat colour, one shape, title and author. */
class DemoCovers(private val context: Context) {
    private class Look(val ground: Int, val shape: Int, val text: Int, val draw: Canvas.(Paint, RectF) -> Unit)

    private fun c(rgb: Int) = rgb or 0xFF000000.toInt()

    private val looks = mapOf(
        "jekyll" to Look(c(0x20262B), c(0xD9C9A3), c(0xF2EBDC)) { p, a ->
            // Half in the light, half in the dark
            val r = a.height() / 2
            drawArc(a.centerX() - r, a.top, a.centerX() + r, a.bottom, 90f, 180f, true, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = r * 0.05f
            drawCircle(a.centerX(), a.centerY(), r * 0.975f, p)
        },
        "holmes" to Look(c(0xB8863B), c(0x2B2118), c(0x2B2118)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.09f
            p.strokeCap = Paint.Cap.ROUND
            val r = a.height() * 0.33f
            drawCircle(a.centerX() - r * 0.4f, a.top + r * 1.2f, r, p)
            drawLine(a.centerX() + r * 0.4f, a.top + r * 2f, a.centerX() + r * 1.2f, a.bottom, p)
        },
        "dracula" to Look(c(0x7A1F22), c(0xF0DDC8), c(0xF0DDC8)) { p, a ->
            drawCircle(a.centerX() + a.width() * 0.1f, a.top + a.height() * 0.4f, a.height() * 0.38f, p)
            p.color = c(0x3A0E12)
            val w = a.width()
            val path = Path().apply {
                moveTo(a.left, a.bottom)
                for ((x, y) in listOf(0.12f to 0.75f, 0.2f to 0.75f, 0.26f to 0.45f, 0.32f to 0.75f, 0.44f to 0.75f, 0.52f to 0.3f, 0.6f to 0.75f, 0.74f to 0.75f, 0.8f to 0.55f, 0.86f to 0.75f, 1f to 0.8f)) lineTo(a.left + w * x, a.top + a.height() * y)
                lineTo(a.right, a.bottom)
                close()
            }
            drawPath(path, p)
        },
        "pride" to Look(c(0xDCD3C2), c(0x5C6E58), c(0x2E3A2E)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.05f
            val r = a.height() * 0.36f
            drawCircle(a.centerX() - r * 0.6f, a.centerY(), r, p)
            drawCircle(a.centerX() + r * 0.6f, a.centerY(), r, p)
        },
        "frankenstein" to Look(c(0x2F4A48), c(0xE8D27A), c(0xEFEBDD)) { p, a ->
            val h = a.height()
            val x = a.centerX()
            drawPath(Path().apply {
                moveTo(x + h * 0.1f, a.top)
                lineTo(x - h * 0.28f, a.top + h * 0.56f)
                lineTo(x - h * 0.02f, a.top + h * 0.56f)
                lineTo(x - h * 0.14f, a.bottom)
                lineTo(x + h * 0.28f, a.top + h * 0.4f)
                lineTo(x + h * 0.02f, a.top + h * 0.4f)
                close()
            }, p)
        },
        "time" to Look(c(0xE7E0D0), c(0xA8492B), c(0x33261F)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.045f
            for (i in 1..4) drawArc(RectF(a.centerX(), a.centerY(), a.centerX(), a.centerY()).apply { inset(-a.height() * 0.12f * i, -a.height() * 0.12f * i) }, -90f, 90f * i - 20f, false, p)
        },
        "moby" to Look(c(0x27485C), c(0xE4E9E6), c(0xE4E9E6)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.05f
            for (row in 0..3) {
                val y = a.top + a.height() * (0.2f + row * 0.22f)
                val step = a.width() / 4
                val path = Path().apply { moveTo(a.left, y) }
                for (i in 0 until 4) path.rQuadTo(step / 2, if (i % 2 == 0) -a.height() * 0.16f else a.height() * 0.16f, step, 0f)
                drawPath(path, p)
            }
        },
        "treasure" to Look(c(0xC9A36A), c(0x8E2B20), c(0x35261A)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.1f
            val r = a.height() * 0.2f
            val x = a.right - r * 1.6f
            drawLine(x - r, a.top, x + r, a.top + 2 * r, p)
            drawLine(x + r, a.top, x - r, a.top + 2 * r, p)
            p.strokeWidth = a.height() * 0.04f
            p.pathEffect = android.graphics.DashPathEffect(floatArrayOf(r * 0.4f, r * 0.3f), 0f)
            drawPath(Path().apply { moveTo(a.left, a.bottom); quadTo(a.centerX() - r, a.top, x - r * 1.4f, a.top + 2.2f * r) }, p)
        },
        "hound" to Look(c(0x3B3A45), c(0xC8CBD6), c(0xE9E8EE)) { p, a ->
            drawCircle(a.right - a.height() * 0.3f, a.top + a.height() * 0.25f, a.height() * 0.2f, p)
            drawPath(Path().apply { moveTo(a.left, a.bottom); quadTo(a.left + a.width() * 0.3f, a.top + a.height() * 0.3f, a.left + a.width() * 0.62f, a.top + a.height() * 0.78f); quadTo(a.right - a.width() * 0.15f, a.top + a.height() * 0.5f, a.right, a.bottom); close() }, p)
        },
        "eyre" to Look(c(0x8A8F86), c(0xF4F1E8), c(0xFFFFFF)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.045f
            val w = a.height() * 0.6f
            drawRect(a.centerX() - w / 2, a.top, a.centerX() + w / 2, a.bottom, p)
            drawLine(a.centerX(), a.top, a.centerX(), a.bottom, p)
            for (i in 1..2) drawLine(a.centerX() - w / 2, a.top + a.height() * i / 3, a.centerX() + w / 2, a.top + a.height() * i / 3, p)
        },
        "alice" to Look(c(0xF0E9DA), c(0xB23A3A), c(0x2B2A33)) { p, a ->
            val s = a.height() * 0.4f
            for ((i, x) in listOf(-1.5f, 0f, 1.5f).withIndex()) {
                val cx = a.centerX() + x * s * 1.1f
                val cy = a.centerY() + (i - 1) * s * 0.25f
                drawPath(Path().apply { moveTo(cx, cy - s); lineTo(cx + s * 0.7f, cy); lineTo(cx, cy + s); lineTo(cx - s * 0.7f, cy); close() }, p)
            }
        },
        "dorian" to Look(c(0x4A2F3D), c(0xD8B36A), c(0xF1E4D0)) { p, a ->
            p.style = Paint.Style.STROKE
            p.strokeWidth = a.height() * 0.06f
            val w = a.height() * 0.38f
            drawOval(a.centerX() - w, a.top, a.centerX() + w, a.bottom, p)
            p.strokeWidth = a.height() * 0.02f
            drawOval(a.centerX() - w * 0.8f, a.top + a.height() * 0.1f, a.centerX() + w * 0.8f, a.bottom - a.height() * 0.1f, p)
        },
    )

    fun draw(id: String, title: String, author: String, tall: Boolean): Bitmap {
        val look = looks.getValue(id)
        val w = 600
        val h = if (tall) 900 else 600
        val bitmap = createBitmap(w, h)
        val canvas = Canvas(bitmap)
        canvas.drawColor(look.ground)
        val edge = 48f
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = look.text
            typeface = ReaderFonts.literata(context, 600)
            textSize = if (title.length > 34) 50f else 62f
        }
        val lines = StaticLayout.Builder.obtain(title, 0, title.length, titlePaint, (w - 2 * edge).toInt()).setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 0.95f).setIncludePad(false).build()
        canvas.withTranslation(edge, edge) { lines.draw(this) }
        val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = look.text
            typeface = ReaderFonts.literata(context, 400)
            textSize = 30f
        }
        canvas.drawText(author, edge, h - edge, small)
        val top = edge + lines.height + 40
        val area = RectF(edge, top, w - edge, h - edge - 72)
        look.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.shape }, area)
        return bitmap
    }
}
