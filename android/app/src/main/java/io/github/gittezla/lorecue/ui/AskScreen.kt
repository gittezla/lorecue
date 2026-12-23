package io.github.gittezla.lorecue.ui

import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.ChatFailure

/** Questions about a book. Every question takes the position along, and the answer ends there. */
internal class AskScreen(host: Shell, private val key: String, private val title: String, private val reach: Reach) : Screen(host) {
    override val showsMini = false

    private var known: Knowledge? = null
    private val page = Page(ctx, bottom = 16)
    private val clear = ctx.button(s(R.string.clear), Kind.TEXT) { askToClear() }
    private val input = EditText(ctx).apply {
        hint = s(R.string.ask_hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        maxLines = 5
        background = ctx.panel()
        setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY.sp)
        setTextColor(ctx.getColor(R.color.ink))
        setHintTextColor(ctx.getColor(R.color.ink_muted))
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        filters = arrayOf(android.text.InputFilter.LengthFilter(BookChat.QUESTION_MAX))
        minimumHeight = ctx.dp(TOUCH)
    }
    private val send = ctx.iconButton(R.drawable.ic_send, s(R.string.send), color = R.color.on_accent) { ask(input.text.toString()) }.apply { background = ctx.round(R.color.accent) }
    private val listener: (String) -> Unit = { if (it == key) render(toEnd = true) }

    override val view: View = ctx.column {
        // Otherwise the keyboard field has the focus from the start
        isFocusableInTouchMode = true
        add(ctx.topBar(s(R.string.ask), { host.onBack() }, clear))
        add(page, MATCH, 0, weight = 1f)
        line()
        add(ctx.row {
            gravity = Gravity.BOTTOM
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            add(input, 0, WRAP, weight = 1f, end = 8)
            add(send, ctx.dp(TOUCH), ctx.dp(TOUCH))
        })
    }

    override fun onShow() {
        lorecue.chat.listeners.addIfAbsent(listener)
        render(toEnd = true)
        if (known == null) host.background({ Knowledge.load(lorecue, key, title, reach) }) {
            known = it
            render(toEnd = false)
        }
    }

    override fun onHide() {
        lorecue.chat.listeners -= listener
    }

    private fun ask(question: String) {
        val k = known ?: return host.toast(R.string.loading)
        // The position of this moment, not the one from when the page was opened
        if (lorecue.chat.ask(key, question, questionSentence(k.text, k.until))) {
            input.text.clear()
            render(toEnd = true)
        }
    }

    private fun render(toEnd: Boolean) {
        val turns = lorecue.chat.turns(key)
        val pending = lorecue.chat.pending(key)
        val failure = lorecue.chat.failure(key)
        clear.visibility = if (turns.isEmpty()) View.GONE else View.VISIBLE
        send.isEnabled = pending == null
        send.alpha = if (pending == null) 1f else 0.4f
        page.content.removeAllViews()
        page.content.apply {
            add(ctx.text(title, Type.LABEL, R.color.ink_muted))
            add(ctx.text(s(R.string.ask_limit), Type.SMALL, R.color.ink_muted), top = 4)
            if (turns.isEmpty() && pending == null) {
                for (example in listOf(R.string.ask_example_1, R.string.ask_example_2, R.string.ask_example_3)) {
                    add(ctx.button(s(example), Kind.OUTLINED) { ask(s(example)) }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }, top = if (example == R.string.ask_example_1) 20 else 8)
                }
            }
            for (t in turns) {
                question(t.question)
                prose(t.answer, top = 8, selectable = true)
                val where = t.chapter.ifBlank { known?.text?.chapterTitle(t.sentence).orEmpty() }
                if (where.isNotEmpty()) add(ctx.text(s(R.string.asked_in, where), Type.SMALL, R.color.ink_muted), top = 8)
            }
            if (pending != null) {
                question(pending)
                add(ctx.text(s(R.string.ask_waiting), Type.LABEL, R.color.ink_muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, top = 8)
            } else if (failure != null) {
                question(failure.question)
                add(ctx.text(explain(failure), Type.LABEL, R.color.danger), top = 8)
                add(ctx.button(s(R.string.ask_again), Kind.OUTLINED) { ask(failure.question) }, WRAP, top = 8)
            }
        }
        if (toEnd && turns.isNotEmpty() || pending != null) page.post { page.fullScroll(View.FOCUS_DOWN) }
    }

    private fun LinearLayout.question(text: String) {
        line(top = 20)
        add(ctx.text(text, Type.HEADING), top = 16)
    }

    private fun explain(f: ChatFailure): String = when (f.kind) {
        ChatFailure.Kind.SERVER -> f.message.ifBlank { s(R.string.ask_failed) }
        ChatFailure.Kind.OFFLINE -> s(R.string.ask_offline)
        ChatFailure.Kind.SIGN_IN -> s(R.string.ask_sign_in)
        ChatFailure.Kind.UNREADABLE -> s(R.string.ask_failed)
        ChatFailure.Kind.RENEWED -> s(R.string.ask_renewed)
        ChatFailure.Kind.REOPEN -> s(R.string.ask_reopen)
        ChatFailure.Kind.LATER -> s(R.string.ask_later)
    }

    private fun askToClear() {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.ask_clear_title)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                lorecue.chat.clear(key)
                render(toEnd = false)
            }
            .show()
    }
}
