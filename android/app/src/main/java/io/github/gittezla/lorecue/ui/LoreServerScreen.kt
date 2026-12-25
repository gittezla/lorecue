package io.github.gittezla.lorecue.ui

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.net.Address
import io.github.gittezla.lorecue.net.ServerProbe
import io.github.gittezla.lorecue.net.ServerProblem

/**
 * The address of the optional Lorecue server. It is the second step of the setup ([first]) and can be opened from the
 * settings later. Without this server the app plays audiobooks, with it there is reading and book knowledge.
 */
internal class LoreServerScreen(host: Shell, private val first: Boolean = false) : Screen(host) {
    override val showsMini = false
    override val setup = first

    private val server = ctx.field(s(R.string.lore_server_address), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    private val plain = ctx.unencryptedNote()
    private val message = ctx.text(type = Type.LABEL, color = R.color.danger).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val button = ctx.button(s(R.string.lore_server_add), Kind.FILLED) { submit() }
    private val skip = ctx.button(s(R.string.lore_server_skip), Kind.TEXT) { finish() }
    private var agreed = ""

    override val view: View = Page(ctx).apply {
        content.apply {
            if (first) add(ctx.text(s(R.string.lore_server_title), Type.BOOK_TITLE), top = 40)
            else add(ctx.topBar(s(R.string.lore_server), { host.onBack() }).apply { setPadding(0, paddingTop, 0, paddingBottom) })
            if (first) {
                add(ctx.text(s(R.string.lore_server_optional), Type.LABEL, R.color.ink_muted), top = 12)
                add(skip, top = 4)
            }
            add(ctx.rows(
                ctx.item(s(R.string.lore_server_follow), s(R.string.lore_server_follow_text), R.drawable.ic_follow),
                ctx.item(s(R.string.lore_server_story), s(R.string.lore_server_story_text), R.drawable.ic_story),
                ctx.item(s(R.string.lore_server_ask), s(R.string.lore_server_ask_text), R.drawable.ic_question),
            ), top = if (first) 20 else 8)
            add(ctx.button(s(R.string.lore_server_guide), Kind.TEXT) { host.openPage("$PROJECT#3-start-the-lorecue-server") }, WRAP, top = 4)
            if (!first) add(ctx.text(s(R.string.lore_server_optional), Type.LABEL, R.color.ink_muted), top = 14)
            add(server, top = 20)
            add(ctx.text(s(R.string.lore_server_token), Type.LABEL), top = 12)
            add(plain, top = 12)
            add(message, top = 12)
            add(button, top = 20)
            add(ctx.text(s(R.string.lore_server_account), Type.SMALL, R.color.ink_muted), top = 16)
        }
    }

    init {
        server.helperText = s(R.string.lore_server_example)
        server.editText?.apply {
            setText(lorecue.prefs.loreUrl)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_DONE) submit()
                id == EditorInfo.IME_ACTION_DONE
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = addressChanged()
            })
        }
        message.visibility = View.GONE
        addressChanged()
    }

    private fun typed() = server.editText?.text?.toString().orEmpty().trim()

    private fun addressChanged() {
        plain.visibility = if (typed().startsWith("http://", ignoreCase = true)) View.VISIBLE else View.GONE
    }

    private fun say(text: String, problem: Boolean = true) {
        message.setTextColor(ctx.getColor(if (problem) R.color.danger else R.color.ink_muted))
        message.text = text
        message.visibility = View.VISIBLE
        button.isEnabled = true
        skip.isEnabled = true
        server.isEnabled = true
    }

    private fun submit() {
        if (!button.isEnabled) return
        val address = typed()
        if (Address.candidates(address).isEmpty()) return say(ctx.explain(ServerProblem.BAD_ADDRESS, s(R.string.lorecue_server_name)))
        say(s(R.string.lore_server_checking), problem = false)
        button.isEnabled = false
        skip.isEnabled = false
        server.isEnabled = false
        host.background({ ServerProbe.lorecue(address) }) { check ->
            if (!host.isCurrent(this)) return@background
            val found = check.address
            when {
                found == null -> say(ctx.explain(check.problem ?: ServerProblem.FAILED, s(R.string.lorecue_server_name)))
                !Address.sameHost(address, found) -> {
                    server.editText?.setText(found)
                    say(s(R.string.lore_server_confirm_host, Address.short(found)), problem = false)
                }
                !Address.encrypted(found) && found != agreed && !address.startsWith("http://", ignoreCase = true) -> {
                    agreed = found
                    server.editText?.setText(found)
                    say(s(R.string.lore_server_confirm_plain), problem = false)
                }
                else -> host.background({ lorecue.setLoreServer(found) }) {
                    host.toast(R.string.lore_server_added)
                    finish()
                }
            }
        }
    }

    private fun finish() {
        lorecue.prefs.setupDone = true
        if (first) host.reset(LibraryScreen(host)) else host.onBack()
    }
}

/** Says that a connection is not encrypted. */
internal fun Context.unencryptedNote(): LinearLayout = row {
    background = panel()
    pad(12, 10)
    add(ImageView(context).apply {
        setImageResource(R.drawable.ic_lock_open)
        setColorFilter(getColor(R.color.ink_muted))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, dp(20), dp(20))
    add(text(getString(R.string.not_encrypted), Type.SMALL), 0, WRAP, weight = 1f, start = 10)
}

/** A sentence for a server that cannot be used. [name] is what was expected there. */
internal fun Context.explain(problem: ServerProblem, name: String): String = when (problem) {
    ServerProblem.BAD_ADDRESS -> getString(R.string.server_bad_address)
    ServerProblem.UNKNOWN_HOST -> getString(R.string.server_unknown_host)
    ServerProblem.REFUSED -> getString(R.string.server_refused)
    ServerProblem.TIMEOUT -> getString(R.string.server_timeout)
    ServerProblem.CERTIFICATE -> getString(R.string.server_certificate)
    ServerProblem.NOT_ENCRYPTED -> getString(R.string.server_not_encrypted)
    ServerProblem.OTHER_SERVICE -> getString(R.string.server_other_service, name)
    ServerProblem.FAILED -> getString(R.string.server_failed)
}
