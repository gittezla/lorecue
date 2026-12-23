package io.github.gittezla.lorecue.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Layout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import io.github.gittezla.lorecue.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * The building blocks of every screen. Colours are in values/colors.xml and values-night/colors.xml, sizes and
 * spacing are here. Controls and lists use the system font. Titles of books and everything that is prose about a book
 * use Literata, so that text from a book looks like a book.
 */

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** Space between the edge of the screen and the content, in dp. */
internal const val EDGE = 20

/** The smallest height of anything that can be tapped, in dp. */
internal const val TOUCH = 48

/** Corner of buttons, fields and panels, and of covers, in dp. */
internal const val CORNER = 8
internal const val COVER_CORNER = 4

/** Text sizes in sp. There are no others. [line] is the distance between lines as a multiple of the size. */
internal enum class Type(val sp: Float, val serif: Boolean = false, val medium: Boolean = false, val line: Float = 1.35f) {
    /** The title of a book on its own page. */
    BOOK_TITLE(25f, serif = true, line = 1.24f),
    SCREEN_TITLE(20f, medium = true, line = 1.25f),
    HEADING(16f, medium = true),
    BODY(16f),

    /** Longer text about a book. */
    PROSE(16.5f, serif = true, line = 1.5f),
    LABEL(14f),
    LABEL_MEDIUM(14f, medium = true),
    SMALL(13f),
}

internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

private val medium: Typeface by lazy { Typeface.create(Typeface.SANS_SERIF, 500, false) }

internal fun Context.text(text: CharSequence = "", type: Type = Type.BODY, color: Int = R.color.ink, lines: Int = 0): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, type.sp)
    setTextColor(getColor(color))
    typeface = if (type.serif) ReaderFonts.literata(this@text, 400) else if (type.medium) medium else Typeface.SANS_SERIF
    lineHeight = (textSize * type.line).toInt()
    if (type.serif) {
        includeFontPadding = false
        @SuppressLint("WrongConstant") // The same value, but the name lint asks for only exists from Android 10 on
        breakStrategy = Layout.BREAK_STRATEGY_HIGH_QUALITY
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
    }
    if (lines > 0) {
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }
}

/** Longer text with a small gap between its paragraphs. */
internal fun LinearLayout.prose(text: String, top: Int = 0, selectable: Boolean = false) {
    text.split(PARAGRAPHS).filter { it.isNotBlank() }.forEachIndexed { i, p ->
        add(context.text(p.trim(), Type.PROSE).apply { setTextIsSelectable(selectable) }, top = if (i == 0) top else 10)
    }
}

private val PARAGRAPHS = Regex("\\n\\s*\\n")

/** The heading of a section. */
internal fun Context.heading(text: CharSequence): TextView = text(text, Type.HEADING).apply { ViewCompat.setAccessibilityHeading(this, true) }

internal enum class Kind { FILLED, OUTLINED, TEXT, DANGER }

internal fun Context.button(text: CharSequence, kind: Kind = Kind.OUTLINED, icon: Int = 0, onClick: () -> Unit): MaterialButton {
    val attr = when (kind) {
        Kind.FILLED -> com.google.android.material.R.attr.materialButtonStyle
        Kind.OUTLINED -> com.google.android.material.R.attr.materialButtonOutlinedStyle
        else -> androidx.appcompat.R.attr.borderlessButtonStyle
    }
    return MaterialButton(this, null, attr).apply {
        this.text = text
        isAllCaps = false
        letterSpacing = 0f
        cornerRadius = dp(CORNER)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = medium
        insetTop = 0
        insetBottom = 0
        minHeight = dp(TOUCH)
        minimumHeight = dp(TOUCH)
        if (kind == Kind.OUTLINED) {
            strokeColor = ColorStateList.valueOf(getColor(R.color.control_line))
            strokeWidth = dp(1)
            setTextColor(getColor(R.color.ink))
            iconTint = ColorStateList.valueOf(getColor(R.color.ink))
        }
        if (kind == Kind.DANGER) setTextColor(getColor(R.color.danger))
        if (icon != 0) {
            setIconResource(icon)
            iconSize = dp(20)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(8)
        }
        setOnClickListener { onClick() }
    }
}

/** A round touch area with an icon in the middle. [label] is read out and shown on a long press. */
internal fun Context.iconButton(icon: Int, label: CharSequence, size: Int = TOUCH, color: Int = R.color.ink, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
    setImageResource(icon)
    setColorFilter(getColor(color))
    scaleType = ImageView.ScaleType.CENTER
    background = ripple(round = true)
    contentDescription = label
    TooltipCompat.setTooltipText(this, label)
    minimumWidth = dp(size)
    minimumHeight = dp(size)
    setOnClickListener { onClick() }
}

/** Touch feedback without a visible area. */
internal fun Context.ripple(round: Boolean = false): RippleDrawable {
    val mask = GradientDrawable().apply {
        setColor(-1)
        if (round) shape = GradientDrawable.OVAL else cornerRadius = dp(CORNER).toFloat()
    }
    return RippleDrawable(ColorStateList.valueOf((getColor(R.color.ink) and 0xFFFFFF) or 0x1F000000), null, mask)
}

/** A plain area in one colour with small corners. */
internal fun Context.panel(color: Int = R.color.surface, corner: Int = CORNER): GradientDrawable = GradientDrawable().apply {
    setColor(getColor(color))
    cornerRadius = dp(corner).toFloat()
}

internal fun Context.column(block: LinearLayout.() -> Unit = {}): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    block()
}

internal fun Context.row(block: LinearLayout.() -> Unit = {}): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    block()
}

/** Little room for text beside each other, on a small phone or with a large font. */
internal val Context.tight: Boolean get() = resources.configuration.run { screenWidthDp / fontScale < 330 }

/** Adds a view. Width and height in pixels or [MATCH] and [WRAP], margins in dp. */
internal fun <T : View> LinearLayout.add(view: T, width: Int = MATCH, height: Int = WRAP, weight: Float = 0f, top: Int = 0, start: Int = 0, end: Int = 0, bottom: Int = 0): T {
    val lp = LinearLayout.LayoutParams(width, height, weight)
    lp.setMargins(context.dp(start), context.dp(top), context.dp(end), context.dp(bottom))
    lp.marginStart = context.dp(start)
    lp.marginEnd = context.dp(end)
    addView(view, lp)
    return view
}

internal fun LinearLayout.line(top: Int = 0, bottom: Int = 0, start: Int = 0) {
    add(View(context).apply { setBackgroundColor(context.getColor(R.color.line)) }, MATCH, context.dp(1).coerceAtLeast(1), top = top, bottom = bottom, start = start)
}

internal fun View.pad(horizontal: Int, vertical: Int) = setPadding(context.dp(horizontal), context.dp(vertical), context.dp(horizontal), context.dp(vertical))

/** A line in a list: title, optional second line and value, and something to do on tap. */
internal fun Context.item(title: CharSequence, second: CharSequence = "", icon: Int = 0, value: CharSequence = "", color: Int = R.color.ink, secondLines: Int = 0, initials: String = "", onClick: (() -> Unit)? = null): LinearLayout = row {
    minimumHeight = dp(56)
    setPadding(0, dp(10), 0, dp(10))
    if (icon != 0) add(ImageView(context).apply {
        setImageResource(icon)
        setColorFilter(getColor(R.color.ink_muted))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, dp(24), dp(24), end = 16)
    if (initials.isNotEmpty()) add(text(initials, Type.LABEL_MEDIUM, R.color.accent, lines = 1).apply {
        gravity = Gravity.CENTER
        // The circle does not grow with the font size of the phone
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(getColor(R.color.accent_soft))
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, dp(40), dp(40), end = 14)
    add(column {
        add(text(title, Type.BODY, color))
        if (second.isNotEmpty()) add(text(second, Type.SMALL, R.color.ink_muted, secondLines).apply { id = android.R.id.text2 }, top = 2)
    }, 0, WRAP, weight = 1f)
    if (value.isNotEmpty()) add(text(value, Type.LABEL, R.color.ink_muted), WRAP, start = 12)
    if (onClick != null) {
        background = ripple()
        isFocusable = true
        setOnClickListener { onClick() }
    }
}

/** The first letters of the first and the last word of a name. Titles with a full stop, such as "Dr.", do not count. */
internal fun initials(name: String): String {
    val words = name.split(' ', '-').filter { w -> w.any { it.isLetterOrDigit() } }
    val named = words.filter { !it.endsWith('.') && it[0].isUpperCase() }.ifEmpty { words }
    return listOfNotNull(named.firstOrNull(), named.lastOrNull().takeIf { named.size > 1 })
        .map { w -> w.first { it.isLetterOrDigit() }.uppercaseChar() }.joinToString("")
}

/** Rows that belong together on one area, with lines between them. */
internal fun Context.rows(vararg rows: View): LinearLayout = column {
    background = panel()
    clipToOutline = true
    rows.forEachIndexed { i, r ->
        if (i > 0) line(start = 16)
        r.setPadding(dp(16), r.paddingTop, dp(16), r.paddingBottom)
        add(r)
    }
}

/** The bar at the top of a screen: back, title and actions. */
internal fun Context.topBar(title: CharSequence, onBack: (() -> Unit)?, vararg actions: View): LinearLayout = row {
    minimumHeight = dp(56)
    setPadding(dp(if (onBack == null) EDGE else 8), dp(4), dp(8), dp(4))
    if (onBack != null) add(iconButton(R.drawable.ic_back, getString(R.string.back), onClick = onBack), dp(TOUCH), dp(TOUCH))
    add(text(title, Type.SCREEN_TITLE, lines = 1).apply { ViewCompat.setAccessibilityHeading(this, true) }, 0, WRAP, weight = 1f, start = if (onBack == null) 0 else 4, end = if (actions.isEmpty()) 12 else 0)
    for (action in actions) add(action, if (action is ImageButton) dp(TOUCH) else WRAP, dp(TOUCH))
}

/** A scrolling page. On wide screens the content stays at a readable width in the middle. */
internal class Page(context: Context, bottom: Int = 32) : ScrollView(context) {
    val content = context.column()
    private val space = context.dp(bottom)

    init {
        isFillViewport = true
        addView(content, MATCH, WRAP)
        content.setPadding(context.dp(EDGE), 0, context.dp(EDGE), space)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = sidePadding(context, MeasureSpec.getSize(widthMeasureSpec))
        if (content.paddingLeft != side) content.setPadding(side, content.paddingTop, side, space)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    companion object {
        private const val WIDEST = 640

        fun sidePadding(context: Context, width: Int): Int = maxOf(context.dp(EDGE), (width - context.dp(WIDEST)) / 2)
    }
}

/** Between two facts in one line. */
internal const val SEPARATOR = " \u00b7 "

internal fun ImageButton.showsPlaying(playing: Boolean) {
    if (tag == playing) return
    tag = playing
    setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    val label = context.getString(if (playing) R.string.pause else R.string.play)
    contentDescription = label
    TooltipCompat.setTooltipText(this, label)
}

/** "23 Dec, 14:05". The app is in English, so the names of the months are too. */
internal fun Context.dayTime(at: Long): String = moment(at, "d MMM, ")

/** "14:05" */
internal fun Context.clock(at: Long): String = moment(at, "")

private fun Context.moment(at: Long, before: String): String =
    DateTimeFormatter.ofPattern(before + if (android.text.format.DateFormat.is24HourFormat(this)) "HH:mm" else "h:mm a", Locale.ENGLISH)
        .format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

/** A field to type in, with a border and its label above. */
internal fun Context.field(label: CharSequence, type: Int): com.google.android.material.textfield.TextInputLayout =
    com.google.android.material.textfield.TextInputLayout(this, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
        hint = label
        val r = dp(CORNER).toFloat()
        setBoxCornerRadii(r, r, r, r)
        addView(com.google.android.material.textfield.TextInputEditText(context).apply {
            inputType = type
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY.sp)
            // Android shows passwords in a typewriter font, which looks odd next to the other fields
            typeface = Typeface.SANS_SERIF
        }, LinearLayout.LayoutParams(MATCH, WRAP))
        typeface = Typeface.SANS_SERIF
    }
