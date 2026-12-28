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
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.data.KeyStoreTrouble
import io.github.gittezla.lorecue.data.StorageFull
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

    /** Another account signed in and the user is being asked, or the data of the old one is being deleted. */
    private var switching = false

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

    /** The app was closed, or the phone turned, while switching accounts. It goes on right there. */
    override fun onShow() {
        if (!lorecue.sameAccount) switchAccount()
    }

    /** The phone was turned during the first sign-in, and the page before this one can no longer go on. */
    override fun onStatusChanged() {
        if (!again && !switching && button.isEnabled && lorecue.api.loggedIn && lorecue.sameAccount && lorecue.prefs.userId.isNotEmpty()) done()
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
                !Address.sameHost(address, found) -> {
                    // A redirect to another server. Show where the password would go before it does
                    server.editText?.setText(found)
                    button.isEnabled = true
                    say(s(R.string.sign_in_confirm_host, Address.short(found)), problem = false)
                }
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
            // A sync that is running would go on with the new account
            lorecue.api.cancel()
            lorecue.sync.alone {
                val before = lorecue.prefs.serverUrl
                lorecue.api.login(address, name, secret)
                lorecue.prefs.serverUrl = address
                // After a failed switch the address in between belongs to nobody's data, the first one counts
                if (lorecue.sameAccount) lorecue.prefs.previousServer = ""
                else if (lorecue.prefs.previousServer.isEmpty()) lorecue.prefs.previousServer = before
            }
            // Another account than before: its positions must not end up in the new one
            val problem = if (!lorecue.sameAccount) OTHER_ACCOUNT else {
                lorecue.welcome()
                null
            }
            // The phone may have been turned in the meantime. The new screen hears of it this way
            lorecue.sync.request(SyncReason.SIGNED_IN)
            problem
        } catch (e: SignInException) {
            s(
                when (e.problem) {
                    SignInException.Problem.WRONG_PASSWORD -> R.string.sign_in_wrong
                    SignInException.Problem.TOO_MANY_TRIES -> R.string.sign_in_too_often
                    SignInException.Problem.OLD_SERVER -> R.string.sign_in_old_server
                    SignInException.Problem.REFUSED -> R.string.sign_in_refused
                },
            )
        } catch (_: StorageFull) {
            s(R.string.sign_in_no_space)
        } catch (_: KeyStoreTrouble) {
            s(R.string.sign_in_key_store)
        } catch (e: IOException) {
            ctx.explain(ServerProbe.problem(e), s(R.string.audiobookshelf))
        }
    }) { problem ->
        when (problem) {
            null -> done()
            // If the page was left, the shell opens a new one that asks
            OTHER_ACCOUNT -> if (host.isCurrent(this)) switchAccount() else host.askForAccount()
            else -> failed(problem)
        }
    }

    private fun failed(text: String) {
        button.isEnabled = true
        say(text)
        message.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    private fun done(switched: Boolean = false) {
        password.editText?.text?.clear()
        button.isEnabled = true
        if (switched) lorecue.sync.request(SyncReason.SIGNED_IN)
        when {
            // The pages below still show books of the old account
            again && !switched && host.onBackFrom(this) -> Unit
            lorecue.hasLore || lorecue.prefs.setupDone -> host.reset(LibraryScreen(host))
            else -> host.reset(LoreServerScreen(host, first = true))
        }
    }

    /**
     * Another account than before: everything of the old one has to leave the phone, otherwise it would end up in the
     * progress and backup of the new one. Always ask first, and say what is only here. Cancel signs out again.
     */
    private fun switchAccount() {
        if (switching) return
        switching = true
        button.isEnabled = false
        // The user has agreed already, and the deleting goes on since before the phone was turned
        if (lorecue.leaving) return replaceAccount()
        host.background({ runCatching { lorecue.wouldLose() }.getOrNull() }) { loss ->
            if (!host.isCurrent(this)) {
                // Two questions could be answered differently, so only the page that is open asks
                switching = false
                return@background host.askForAccount()
            }
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.other_account_title)
                .setMessage((listOf(s(R.string.other_account_text)) + ctx.lost(loss)).joinToString("\n\n"))
                .setCancelable(false)
                .setNegativeButton(R.string.cancel) { _, _ -> keepAccount() }
                .setPositiveButton(R.string.other_account_go) { _, _ -> replaceAccount() }
                .show()
        }
    }

    private fun replaceAccount() {
        say(s(R.string.other_account_running), problem = false)
        lorecue.leaving = true
        // The player still writes its position while unloading, so do that before deleting and on the main thread
        PlaybackService.instance?.unload()
        host.background({ runCatching { lorecue.switchAccount() }.isSuccess }) { ok ->
            switching = false
            if (ok) done(switched = true) else failed(s(R.string.other_account_failed))
        }
    }

    /** The data on the phone stays, and with it the account it belongs to, signed out. */
    private fun keepAccount() = host.background({
        // The address first. Signing out can take a while, and the tokens know their own server
        lorecue.prefs.previousServer.takeIf { it.isNotEmpty() }?.let { lorecue.prefs.serverUrl = it }
        lorecue.prefs.previousServer = ""
        lorecue.api.logout()
    }) {
        switching = false
        host.reset(LibraryScreen(host))
        host.toast(R.string.other_account_cancelled)
    }

    private companion object {
        const val OTHER_ACCOUNT = "other account"
    }
}

/** What would be lost, in words. If it could not be counted, say that something may be. */
internal fun android.content.Context.lost(loss: Lorecue.Loss?): List<String> = listOfNotNull(
    loss?.positions?.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.sign_out_pending, it, it) },
    if (loss?.reading == false) null else getString(R.string.sign_out_reading),
)
