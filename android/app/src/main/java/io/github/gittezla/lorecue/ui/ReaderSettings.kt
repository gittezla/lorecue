package io.github.gittezla.lorecue.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.data.ReaderLook
import io.github.gittezla.lorecue.data.ReadyTheme
import java.util.Locale
import kotlin.math.roundToInt

/** How the reader looks, as a panel at the bottom. The page above stays visible and shows every change at once. */
internal class ReaderSettings(
    private val ctx: Context,
    private val look: ReaderLook,
    private val onChange: () -> Unit,
    /** A font file should be chosen. */
    private val onPickFont: () -> Unit,
    private val onClose: () -> Unit,
) {
    private var tab = 0

    /** Bring the controls of the open tab in line with the settings. */
    private val updates = ArrayList<() -> Unit>()
    private val body = ScrollView(ctx)
    private val tabs = TABS.mapIndexed { i, name -> ctx.chip(ctx.getString(name)) { show(i) } }

    val view: View = ctx.column {
        setBackgroundColor(ctx.getColor(R.color.surface))
        isClickable = true
        line()
        add(ctx.row {
            setPadding(ctx.dp(EDGE), ctx.dp(6), ctx.dp(10), 0)
            // With a large font the tabs scroll, and "Done" always stays
            add(HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(ctx.row { for (t in tabs) add(t, WRAP, ctx.dp(TOUCH), end = 8) })
            }, 0, WRAP, weight = 1f)
            add(ctx.button(ctx.getString(R.string.done), Kind.TEXT) { onClose() }, WRAP)
        })
        add(body, MATCH, ctx.dp(290))
    }

    fun show(index: Int) {
        tab = index.coerceIn(0, TABS.lastIndex)
        rebuild()
        body.scrollTo(0, 0)
    }

    /** Builds the open tab again, for example after a font was loaded. */
    fun rebuild() {
        updates.clear()
        tabs.forEachIndexed { i, t -> t.choose(i == tab) }
        body.removeAllViews()
        body.addView(ctx.column {
            setPadding(ctx.dp(EDGE), ctx.dp(4), ctx.dp(EDGE), ctx.dp(16))
            when (tab) {
                0 -> textTab()
                1 -> pageTab()
                2 -> themesTab()
                else -> readingTab()
            }
        })
        refresh()
    }

    private fun refresh() = updates.forEach { it() }

    private fun changed() {
        refresh()
        onChange()
    }

    // ---- Controls ----

    private fun LinearLayout.caption(text: Int) = add(ctx.text(ctx.getString(text), Type.SMALL, R.color.ink_muted), top = 12)

    /** Several options in a row that scrolls if they do not fit. */
    private fun LinearLayout.choice(name: Int, options: List<Pair<Int, String>>, get: () -> String, set: (String) -> Unit) {
        caption(name)
        add(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(ctx.row {
                for ((label, value) in options) {
                    val chip = ctx.chip(ctx.getString(label)) {
                        set(value)
                        changed()
                    }
                    updates += { chip.choose(get() == value) }
                    add(chip, WRAP, ctx.dp(TOUCH), end = 8)
                }
            })
        })
    }

    private fun LinearLayout.onOff(name: Int, get: () -> Boolean, set: (Boolean) -> Unit) {
        val switch = MaterialSwitch(ctx).apply {
            text = ctx.getString(name)
            setTextColor(ctx.getColor(R.color.ink))
            textSize = Type.LABEL.sp
            minHeight = ctx.dp(TOUCH)
        }
        updates += { if (switch.isChecked != get()) switch.isChecked = get() }
        switch.setOnClickListener {
            set(switch.isChecked)
            changed()
        }
        add(switch)
    }

    private fun LinearLayout.slider(name: Int, min: Int, max: Int, get: () -> Int, text: (Int) -> String, set: (Int) -> Unit) {
        val shown = ctx.text(type = Type.SMALL)
        add(ctx.row {
            add(ctx.text(ctx.getString(name), Type.SMALL, R.color.ink_muted), 0, WRAP, weight = 1f)
            add(shown, WRAP)
        }, top = 12)
        val bar = SeekBar(ctx).apply {
            val accent = ColorStateList.valueOf(ctx.getColor(R.color.accent))
            progressTintList = accent
            thumbTintList = accent
            this.max = max - min
            contentDescription = ctx.getString(name)
            minimumHeight = ctx.dp(36)
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                set(progress + min)
                changed()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        updates += {
            val value = get().coerceIn(min, max)
            shown.text = text(value)
            if (bar.progress != value - min) bar.progress = value - min
        }
        add(bar, top = 2)
    }

    private fun tile(fill: Int, chosen: Boolean) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = ctx.dp(CORNER).toFloat()
        setStroke(ctx.dp(if (chosen) 2 else 1), ctx.getColor(if (chosen) R.color.accent else R.color.line))
    }

    // ---- Text ----

    private fun LinearLayout.textTab() {
        slider(R.string.look_size, ReaderLook.FONT_MIN, ReaderLook.FONT_MAX, { look.fontSp }, { "$it" }, { look.fontSp = it })
        caption(R.string.look_font)
        add(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            val tiles = ReaderFonts.all.map { it.id to fontTile(it) }
            addView(ctx.row { for ((_, tile) in tiles) add(tile, ctx.dp(104), WRAP, end = 8) })
            // The chosen font should be visible even if it is the last one
            post { tiles.firstOrNull { it.first == look.font }?.second?.let { scrollTo((it.right - width).coerceAtLeast(0), 0) } }
        }, top = 6)
        slider(R.string.look_weight, 0, WEIGHTS.lastIndex, { (look.weight - 300) / 100 }, { ctx.getString(WEIGHTS[it]) }, { look.weight = 300 + it * 100 })
    }

    private fun fontTile(font: ReaderFont): View {
        val own = font.id == ReaderFonts.OWN
        val missing = own && look.ownFontFile.length() == 0L
        val name = if (own) look.ownFontName.ifEmpty { ctx.getString(R.string.font_add) } else font.label
        return ctx.column {
            pad(6, 8)
            add(ctx.text(if (missing) "+" else "Aa").apply {
                gravity = Gravity.CENTER
                textSize = 21f
                if (!missing) typeface = ReaderFonts.sample(ctx, font.id, look.ownFontFile)
            }, MATCH, ctx.dp(36))
            add(ctx.text(name, Type.SMALL, lines = 1).apply { gravity = Gravity.CENTER })
            contentDescription = name
            setOnClickListener {
                // A second tap on the own font chooses another file
                if (own && (missing || look.font == font.id)) onPickFont() else {
                    look.font = font.id
                    changed()
                }
            }
            updates += { background = tile(ctx.getColor(R.color.ground), look.font == font.id && !missing) }
        }
    }

    // ---- Page ----

    private fun LinearLayout.pageTab() {
        caption(R.string.look_page)
        add(ctx.row {
            for (colors in PageColors.all(ctx)) {
                val swatch = ctx.text("Aa", Type.PROSE).apply {
                    gravity = Gravity.CENTER
                    setTextColor(colors.text)
                    pad(0, 9)
                }
                updates += { swatch.background = tile(colors.background, look.page == colors.name) }
                add(ctx.column {
                    add(swatch)
                    add(ctx.text(ctx.getString(colors.label), Type.SMALL, R.color.ink_muted, lines = 1).apply { gravity = Gravity.CENTER }, top = 3)
                    contentDescription = ctx.getString(colors.label)
                    setOnClickListener {
                        look.page = colors.name
                        changed()
                    }
                }, 0, WRAP, weight = 1f, end = 6)
            }
        }, top = 6)
        slider(R.string.look_spacing, 0, 20, { ((look.spacing - 1f) * 20).roundToInt() }, { String.format(Locale.ROOT, "%.2f", 1f + it / 20f) }, { look.spacing = 1f + it / 20f })
        slider(
            R.string.look_margin, 0, (ReaderLook.MARGIN_MAX - ReaderLook.MARGIN_MIN) / 2, { (look.margin - ReaderLook.MARGIN_MIN) / 2 },
            { "${ReaderLook.MARGIN_MIN + it * 2}" }, { look.margin = ReaderLook.MARGIN_MIN + it * 2 },
        )
        onOff(R.string.look_justify, { look.justify }, { look.justify = it })
        onOff(R.string.look_hyphens, { look.hyphens }, { look.hyphens = it })
        onOff(R.string.look_indent, { look.indent }, { look.indent = it })
    }

    // ---- Themes ----

    private fun LinearLayout.themesTab() {
        choice(
            R.string.look_ready_themes, READY.map { (theme, label) -> label to theme.name },
            { ReadyTheme.entries.firstOrNull { it.on(look.theme) == look.theme }?.name.orEmpty() }, { look.theme = ReadyTheme.valueOf(it).on(look.theme) },
        )
        add(ctx.text(ctx.getString(R.string.look_ready_themes_hint), Type.SMALL, R.color.ink_muted), top = 2)
        val own = look.ownThemes()
        caption(R.string.look_own_themes)
        for ((name, theme) in own) add(ctx.row {
            val chip = ctx.chip(name) {
                look.theme = theme
                changed()
            }
            updates += { chip.choose(look.theme == theme) }
            // The chip only takes the width of its name, a long name leaves room for the button
            add(ctx.row { add(chip, WRAP, ctx.dp(TOUCH)) }, 0, WRAP, weight = 1f, end = 8)
            add(ctx.iconButton(R.drawable.ic_close, ctx.getString(R.string.look_delete_theme, name), color = R.color.ink_muted) {
                look.deleteTheme(name)
                rebuild()
            }, ctx.dp(TOUCH), ctx.dp(TOUCH))
        })
        if (own.isEmpty()) add(ctx.text(ctx.getString(R.string.look_own_themes_hint), Type.SMALL, R.color.ink_muted), top = 2)
        add(ctx.button(ctx.getString(R.string.look_save_theme)) { nameTheme(own.map { it.first }) }, WRAP, top = 10)
    }

    /** Asks for the name of a new theme. */
    private fun nameTheme(taken: List<String>) {
        val proposal = generateSequence(1) { it + 1 }.map { ctx.getString(R.string.look_theme_name, it) }.first { it !in taken }
        val field = ctx.field(ctx.getString(R.string.look_name), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply {
            helperText = ctx.getString(R.string.look_name_hint)
            editText?.filters = arrayOf(InputFilter.LengthFilter(NAME_MAX))
            editText?.setText(proposal)
            editText?.setSelectAllOnFocus(true)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.look_save_theme)
            .setView(FrameLayout(ctx).apply {
                pad(24, 8)
                addView(field)
            })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                look.saveTheme(field.editText?.text?.toString()?.trim().orEmpty().ifEmpty { proposal })
                rebuild()
            }
            .show()
    }

    // ---- Reading ----

    private fun LinearLayout.readingTab() {
        choice(
            R.string.look_mark,
            listOf(R.string.mark_fill to "fill", R.string.mark_colour to "colour", R.string.mark_line to "line", R.string.mark_focus to "focus", R.string.off to "off"),
            { look.mark }, { look.mark = it },
        )
        choice(
            R.string.look_progress,
            listOf(
                R.string.progress_page to "page", R.string.progress_chapter to "chapter", R.string.progress_time_chapter to "time_chapter",
                R.string.progress_time_book to "time_book", R.string.progress_percent to "percent", R.string.off to "off",
            ),
            { look.progress }, { look.progress = it },
        )
        slider(R.string.look_brightness, 0, 100, { look.brightness.coerceAtLeast(0) }, { if (it == 0) ctx.getString(R.string.brightness_phone) else "$it%" }, { look.brightness = if (it == 0) -1 else it })
        onOff(R.string.look_full_page, { look.fullPage }, { look.fullPage = it })
        onOff(R.string.look_clock, { look.clock }, { look.clock = it })
        onOff(R.string.look_slide, { look.slide }, { look.slide = it })
    }

    private companion object {
        val TABS = listOf(R.string.look_tab_text, R.string.look_tab_page, R.string.look_tab_themes, R.string.look_tab_reading)
        val READY = listOf(
            ReadyTheme.COMPACT to R.string.theme_compact, ReadyTheme.STANDARD to R.string.theme_standard,
            ReadyTheme.LARGE to R.string.theme_large, ReadyTheme.EXTRA_LARGE to R.string.theme_extra_large,
        )
        const val NAME_MAX = 30
        val WEIGHTS = listOf(R.string.weight_light, R.string.weight_regular, R.string.weight_medium, R.string.weight_semibold, R.string.weight_bold)
    }
}
