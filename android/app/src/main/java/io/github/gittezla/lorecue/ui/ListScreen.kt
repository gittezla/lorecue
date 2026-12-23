package io.github.gittezla.lorecue.ui

import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.ReadBook

/** A list of places to jump to: contents, bookmarks, mentions. Choosing one closes the list. */
internal class ListScreen(
    host: Shell,
    title: String,
    entries: List<Pair<Entry, () -> Unit>>,
    /** The entry the user is at, -1 without. */
    current: Int = -1,
    empty: String = "",
) : Screen(host) {
    class Entry(val title: CharSequence, val second: String = "", val value: String = "")

    override val showsMini = false

    override val view: View = ctx.column {
        add(ctx.topBar(title, { host.onBack() }))
        val page = Page(ctx)
        if (entries.isEmpty()) page.content.add(ctx.text(empty, color = R.color.ink_muted), top = 8)
        entries.forEachIndexed { i, (e, go) ->
            val row = ctx.item(e.title, if (i == current) s(R.string.you_are_here) else e.second, value = e.value, color = if (i == current) R.color.accent else R.color.ink) {
                host.onBack()
                go()
            }
            page.content.add(row)
            if (i == current) page.post { page.scrollTo(0, (row.top - page.height / 3).coerceAtLeast(0)) }
        }
        add(page, MATCH, 0, weight = 1f)
    }
}

/** Search in the text, only up to where the reader is. */
internal class FindScreen(
    host: Shell,
    private val text: ReadBook,
    private val limit: () -> Int,
    private val describe: (Int) -> ListScreen.Entry,
    private val onPick: (Int) -> Unit,
) : Screen(host) {
    override val showsMini = false

    private val input = EditText(ctx).apply {
        hint = s(R.string.search_text)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine()
        background = null
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY.sp)
        setTextColor(ctx.getColor(R.color.ink))
        setHintTextColor(ctx.getColor(R.color.ink_muted))
        minimumHeight = ctx.dp(TOUCH)
    }
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.row {
            setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
            add(ctx.iconButton(R.drawable.ic_back, s(R.string.back)) { host.onBack() }, ctx.dp(TOUCH), ctx.dp(TOUCH))
            add(input, 0, WRAP, weight = 1f, start = 4)
            add(ctx.iconButton(R.drawable.ic_close, s(R.string.clear)) { input.text.clear() }, ctx.dp(TOUCH), ctx.dp(TOUCH))
        })
        add(page, MATCH, 0, weight = 1f)
    }

    init {
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = find()
        })
        find()
    }

    override fun onShow() {
        input.requestFocus()
        input.post { ctx.getSystemService(InputMethodManager::class.java).showSoftInput(input, 0) }
    }

    private fun find() {
        val query = input.text.toString().trim()
        page.content.removeAllViews()
        val hits = text.find(query, MOST, limit())
        page.content.add(
            ctx.text(
                when {
                    query.length < 2 -> s(R.string.search_text_hint)
                    hits.isEmpty() -> s(R.string.search_text_nothing)
                    hits.size >= MOST -> s(R.string.search_text_many, MOST)
                    else -> n(R.plurals.search_text_hits, hits.size)
                },
                Type.SMALL, R.color.ink_muted,
            ),
            top = 4, bottom = 4,
        )
        for (hit in hits) {
            val e = describe(hit)
            page.content.add(ctx.item(marked(e.title.toString(), query), e.second) {
                host.onBack()
                onPick(hit)
            })
        }
    }

    private fun marked(sentence: String, query: String): CharSequence {
        val at = sentence.indexOf(query, ignoreCase = true)
        if (at < 0) return sentence
        return SpannableString(sentence).apply { setSpan(BackgroundColorSpan(ctx.getColor(R.color.page_mark)), at, at + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }

    private companion object {
        const val MOST = 100
    }
}
