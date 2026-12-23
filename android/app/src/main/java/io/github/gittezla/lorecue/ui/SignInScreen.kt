package io.github.gittezla.lorecue.ui

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.net.Address
import io.github.gittezla.lorecue.net.ServerProbe
import io.github.gittezla.lorecue.net.ServerProblem
import io.github.gittezla.lorecue.net.SignInException
import io.github.gittezla.lorecue.playback.PlaybackService
import io.github.gittezla.lorecue.sync.SyncReason
import java.io.IOException

/**
 * The first screen: address of the Audiobookshelf server, user name and password. The address is checked before the
 * password goes there. The password is used for that one request and not stored, only the tokens are.
 *
 * With [again] the sign-in has expired: the screen lies on top of the app and Back leaves it.
 */
internal class SignInScreen(host: Shell, private val again: Boolean = false) : Screen(host) {
    override val showsMini = false
    override val setup = true

    private val server = ctx.field(s(R.string.sign_in_address), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    private val user = ctx.field(s(R.string.sign_in_user), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    private val password = ctx.field(s(R.string.sign_in_password), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
        endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
    }
    private val plain = ctx.unencryptedNote()
    private val message = ctx.text(type = Type.LABEL, color = R.color.danger).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val button = ctx.button(s(R.string.sign_in), Kind.FILLED) { submit() }

    /** The address without encryption the user has been told about. A second tap goes on with it. */
    private var agreed = ""

    override val view: View = Page(ctx).apply {
        content.apply {
            if (again) add(ctx.topBar(s(R.string.sign_in), { host.onBack() }).apply { setPadding(0, paddingTop, 0, paddingBottom) })
            else {
                add(ctx.row {
                    add(ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_mark)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, ctx.dp(36), ctx.dp(36))
                    add(ctx.text(s(R.string.app_name), Type.BOOK_TITLE), 0, WRAP, weight = 1f, start = 12)
                }, top = 40)
                add(ctx.text(s(R.string.sign_in_intro), Type.BODY), top = 20)
                add(ctx.text(s(R.string.sign_in_needs), Type.LABEL, R.color.ink_muted), top = 8)
            }
            add(server, top = 24)
            add(plain, top = 8)
            add(user, top = 12)
            add(password, top = 12)
            add(message, top = 12)
            add(button, top = 20)
            add(ctx.text(s(R.string.sign_in_privacy), Type.SMALL, R.color.ink_muted), top = 16)
        }
    }

    init {
        server.helperText = s(R.string.sign_in_address_example)
        server.editText?.apply {
            setText(lorecue.prefs.serverUrl)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = addressChanged()
            })
        }
        user.editText?.setAutofillHints(View.AUTOFILL_HINT_USERNAME)
        password.editText?.apply {
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_DONE) submit()
                id == EditorInfo.IME_ACTION_DONE
            }
        }
        message.visibility = View.GONE
        addressChanged()
    }

    private fun typed(field: TextInputLayout) = field.editText?.text?.toString().orEmpty()

    private fun addressChanged() {
        val address = typed(server).trim()
        plain.visibility = if (address.startsWith("http://", ignoreCase = true)) View.VISIBLE else View.GONE
    }

    private fun say(text: String, problem: Boolean = true) {
        message.setTextColor(ctx.getColor(if (problem) R.color.danger else R.color.ink_muted))
        message.text = text
        message.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun submit() {
        if (!button.isEnabled) return
        val address = typed(server)
        val name = typed(user).trim()
        val secret = typed(password)
        when {
            Address.candidates(address).isEmpty() -> return say(ctx.explain(ServerProblem.BAD_ADDRESS, s(R.string.audiobookshelf)))
            name.isEmpty() || secret.isEmpty() -> return say(s(R.string.sign_in_incomplete))
        }
        button.isEnabled = false
        say(s(R.string.sign_in_running), problem = false)
        host.background({ ServerProbe.audiobookshelf(address) }) { check ->
            val found = check.address
            when {
                found == null -> failed(ctx.explain(check.problem ?: ServerProblem.FAILED, s(R.string.audiobookshelf)))
                !Address.encrypted(found) && found != agreed && !address.trim().startsWith("http://", ignoreCase = true) -> {
                    // Nobody typed http, so say it before the password goes there
                    agreed = found
                    server.editText?.setText(found)
                    button.isEnabled = true
                    say(s(R.string.sign_in_confirm_plain), problem = false)
                }
                else -> signIn(found, name, secret)
            }
        }
    }

    private fun signIn(address: String, name: String, secret: String) = host.background({
        try {
            lorecue.api.login(address, name, secret)
            lorecue.prefs.serverUrl = address
            val before = lorecue.prefs.userId
            // Another account than before: its positions must not end up in the new one
            if (before.isNotEmpty() && before != lorecue.api.userId) OTHER_ACCOUNT else {
                welcome()
                null
            }
        } catch (e: SignInException) {
            s(
                when (e.problem) {
                    SignInException.Problem.WRONG_PASSWORD -> R.string.sign_in_wrong
                    SignInException.Problem.TOO_MANY_TRIES -> R.string.sign_in_too_often
                    SignInException.Problem.OLD_SERVER -> R.string.sign_in_old_server
                    SignInException.Problem.REFUSED -> R.string.sign_in_refused
                },
            )
        } catch (e: IOException) {
            ctx.explain(ServerProbe.problem(e), s(R.string.audiobookshelf))
        }
    }) { problem ->
        when (problem) {
            null -> done()
            OTHER_ACCOUNT -> switchAccount()
            else -> failed(problem)
        }
    }

    /** Takes over the account that signed in. Blocks. */
    private fun welcome() {
        lorecue.prefs.userId = lorecue.api.userId
        lorecue.log("Signed in")
        runCatching { lorecue.refreshLibrary() }
    }

    private fun failed(text: String) {
        button.isEnabled = true
        say(text)
        message.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    private fun done() {
        password.editText?.text?.clear()
        button.isEnabled = true
        lorecue.sync.request(SyncReason.SIGNED_IN)
        when {
            again && host.onBackFrom(this) -> Unit
            lorecue.hasLore || lorecue.prefs.setupDone -> host.reset(LibraryScreen(host))
            else -> host.reset(LoreServerScreen(host, first = true))
        }
    }

    /**
     * Another account than before: everything of the old one has to leave the phone, otherwise it would end up in the
     * progress and backup of the new one. If some of it is only here, ask first; Cancel signs out again.
     */
    private fun switchAccount() {
        fun go() {
            // The player still writes its position while unloading, so do that before deleting and on the main thread
            PlaybackService.instance?.unload()
            host.background({
                lorecue.wipeAccount()
                welcome()
            }) { done() }
        }
        if (lorecue.sync.status.pending == 0 && !lorecue.backup.unsaved) return go()
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.other_account_title)
            .setMessage(R.string.other_account_text)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> host.background({ lorecue.api.logout() }) { failed(s(R.string.other_account_cancelled)) } }
            .setPositiveButton(R.string.other_account_go) { _, _ -> go() }
            .show()
    }

    private companion object {
        const val OTHER_ACCOUNT = "other account"
    }
}
