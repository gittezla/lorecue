package io.github.gittezla.lorecue.ui

import android.text.format.Formatter
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.isEmpty
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.MainActivity
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.data.ServerBackup
import io.github.gittezla.lorecue.data.TextLoader
import io.github.gittezla.lorecue.data.Theme
import io.github.gittezla.lorecue.net.Address
import io.github.gittezla.lorecue.playback.PlaybackService
import io.github.gittezla.lorecue.sync.SyncReason

internal class SettingsScreen(host: Shell) : Screen(host) {
    override val route = "settings"

    private val page = Page(ctx)
    private var used = ""

    /** How many texts are missing on the phone and how large they are, null before that was counted. */
    private var missing: Pair<Int, Long>? = null
    private var textsRow: View? = null
    private val onTexts: (TextLoader.End?) -> Unit = { showTexts(it) }

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.settings), { host.onBack() }))
        add(page, MATCH, 0, weight = 1f)
    }

    override fun onShow() {
        lorecue.texts.listeners.addIfAbsent(onTexts)
        render()
        measure()
    }

    override fun onHide() {
        lorecue.texts.listeners -= onTexts
        busy(null)
    }

    override fun onStatusChanged() = render()

    override fun onDataChanged() = measure()

    private fun measure() = host.background({
        lorecue.downloads.usedBytes() + lorecue.read.usedBytes() to lorecue.read.missing().let { list -> list.size to list.sumOf { it.second } }
    }) { (bytes, open) ->
        used = Formatter.formatShortFileSize(ctx, bytes)
        missing = open
        render()
    }

    // ---- The texts of all books ----

    /** While texts are fetched only the line with the numbers changes, so that a tap on the row is not lost. */
    private fun showTexts(end: TextLoader.End?) {
        val line = textsRow?.findViewById<TextView>(android.R.id.text2)
        if (end == null && line != null && lorecue.texts.progress != null) line.text = textsProgress() else render()
        if (end == null) return
        measure()
        host.toast(
            when (end) {
                TextLoader.End.DONE -> R.string.texts_done
                TextLoader.End.INCOMPLETE -> R.string.texts_incomplete
                TextLoader.End.OFFLINE -> R.string.texts_offline
                TextLoader.End.NO_SPACE -> R.string.texts_no_space
            },
        )
    }

    private fun textsProgress(): String {
        val now = lorecue.texts.progress
        return if (now == null || now.total == 0) s(R.string.texts_starting) else s(R.string.texts_progress, now.done, now.total)
    }

    private fun textsRow(): View? {
        if (lorecue.texts.progress != null) return ctx.item(s(R.string.texts_running), textsProgress(), value = s(R.string.texts_stop)) {
            lorecue.texts.stop()
            render()
            measure()
        }
        val (count, bytes) = missing ?: return null
        if (count == 0) return if (lorecue.read.all().isEmpty()) null else ctx.item(s(R.string.texts_all), s(R.string.texts_all_hint))
        val books = n(R.plurals.books, count)
        return ctx.item(s(R.string.texts_load), if (bytes > 0) s(R.string.texts_load_size, books, Formatter.formatShortFileSize(ctx, bytes)) else books) {
            lorecue.texts.start()
            render()
        }
    }

    private fun LinearLayout.section(title: Int, vararg rows: View) {
        add(ctx.text(s(title), Type.LABEL_MEDIUM, R.color.ink_muted).apply { ViewCompat.setAccessibilityHeading(this, true) }, top = if (isEmpty()) 4 else 24, bottom = 8)
        add(ctx.rows(*rows))
    }

    private fun address(url: String) = Address.short(url) + if (Address.encrypted(url)) "" else SEPARATOR + s(R.string.not_encrypted_short)

    private fun lock(url: String) = if (Address.encrypted(url)) R.drawable.ic_lock else R.drawable.ic_lock_open

    private fun render() {
        val prefs = lorecue.prefs
        page.content.removeAllViews()
        page.content.apply {
            section(
                R.string.audiobookshelf,
                ctx.item(lorecue.api.username.ifBlank { s(R.string.signed_out) }, address(prefs.serverUrl), lock(prefs.serverUrl)),
                ctx.item(s(R.string.sync_now), ctx.syncText(lorecue)) { lorecue.sync.request(SyncReason.MANUAL) },
                ctx.item(s(R.string.sign_out), color = R.color.danger) { signOut() },
            )
            if (lorecue.hasLore) {
                val at = lorecue.backup.savedAt
                section(R.string.lore_server, *listOfNotNull(
                    ctx.item(address(prefs.loreUrl), s(if (prefs.canAsk) R.string.lore_server_can_ask else R.string.lore_server_cannot_ask), lock(prefs.loreUrl)) { host.open(LoreServerScreen(host)) },
                    if (prefs.summaryAccess != SummaryAccess.NONE) ctx.item(s(R.string.ai_title), s(R.string.ai_settings_text)) { host.open(AiScreen(host)) } else null,
                    ctx.item(s(R.string.backup_now), if (at > 0) s(R.string.backup_last, ctx.dayTime(at)) else s(R.string.backup_none)) { backUp() },
                    ctx.item(s(R.string.lore_server_remove)) { removeLoreServer() },
                ).toTypedArray())
            } else section(R.string.lore_server, ctx.item(s(R.string.lore_server_set_up), s(R.string.lore_server_intro), color = R.color.accent) { host.open(LoreServerScreen(host)) })

            section(R.string.appearance, ctx.item(s(R.string.theme), value = s(themeName(prefs.theme))) { chooseTheme() })
            section(
                R.string.playback,
                ctx.item(s(R.string.skip_back_by), value = n(R.plurals.seconds, prefs.jumpBack)) { chooseSkip(R.string.skip_back_by, prefs.jumpBack) { prefs.jumpBack = it } },
                ctx.item(s(R.string.skip_forward_by), value = n(R.plurals.seconds, prefs.jumpForward)) { chooseSkip(R.string.skip_forward_by, prefs.jumpForward) { prefs.jumpForward = it } },
            )
            textsRow = if (lorecue.hasLore) textsRow() else null
            section(R.string.storage, *listOfNotNull(
                ctx.item(s(R.string.storage_used), s(R.string.storage_hint), value = used),
                textsRow,
                ctx.item(s(R.string.storage_clear)) { clearStorage() },
            ).toTypedArray())
            section(
                R.string.about,
                ctx.item(s(R.string.app_name), s(R.string.about_text), value = lorecue.version),
                ctx.item(s(R.string.project_page), s(R.string.project_page_text)) { host.openPage(PROJECT) },
                ctx.item(s(R.string.licences)) { host.open(LicencesScreen(host)) },
                ctx.item(s(R.string.log), s(R.string.log_hint)) { host.open(LogScreen(host)) },
            )
        }
    }

    private fun themeName(t: Theme) = when (t) {
        Theme.SYSTEM -> R.string.theme_system
        Theme.LIGHT -> R.string.theme_light
        Theme.DARK -> R.string.theme_dark
    }

    private fun chooseTheme() {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(Theme.entries.map { s(themeName(it)) }.toTypedArray(), lorecue.prefs.theme.ordinal) { dialog, i ->
                dialog.dismiss()
                lorecue.prefs.theme = Theme.entries[i]
                render()
                MainActivity.applyTheme(Theme.entries[i])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun chooseSkip(title: Int, now: Int, set: (Int) -> Unit) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setSingleChoiceItems(SKIPS.map { n(R.plurals.seconds, it) }.toTypedArray(), SKIPS.indexOf(now)) { dialog, i ->
                dialog.dismiss()
                set(SKIPS[i])
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun backUp() = host.background({ lorecue.backup.secure() }) { result ->
        host.toast(
            when (result) {
                ServerBackup.Result.SAVED -> R.string.backup_saved
                ServerBackup.Result.UNCHANGED -> R.string.backup_unchanged
                ServerBackup.Result.EMPTY -> R.string.backup_empty
                ServerBackup.Result.OFFER -> R.string.backup_answer_first
                ServerBackup.Result.OFFLINE -> R.string.backup_offline
                ServerBackup.Result.TOO_LARGE -> R.string.backup_too_large
                ServerBackup.Result.FAILED -> R.string.backup_failed
                ServerBackup.Result.OTHER_ACCOUNT -> R.string.backup_other_account
            },
        )
        render()
    }

    private fun removeLoreServer() {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.lore_server_remove_title)
            .setMessage(R.string.lore_server_remove_text)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ -> host.background({ lorecue.setLoreServer("") }) { onShow() } }
            .show()
    }

    private fun clearStorage() {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.storage_clear_title)
            .setMessage(R.string.storage_clear_text)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                PlaybackService.instance?.unload()
                lorecue.texts.stop(discard = true)
                host.background({
                    lorecue.downloads.deleteAll()
                    lorecue.read.all().forEach { lorecue.read.drop(it.key) }
                }) { measure() }
            }
            .show()
    }

    private var wait: AlertDialog? = null

    /** Says what is going on and keeps everything else from being tapped. null ends it. */
    private fun busy(text: Int?) {
        wait?.dismiss()
        wait = text?.let { MaterialAlertDialogBuilder(ctx).setMessage(it).setCancelable(false).show() }
    }

    /**
     * Signing out deletes positions, bookmarks and questions, so send and back them up first and say what would be lost.
     * The player goes first, so that its last position is among them.
     */
    private fun signOut() {
        if (wait != null) return
        PlaybackService.instance?.unload()
        busy(R.string.sign_out_running)
        host.background({ runCatching { lorecue.secure() }.getOrNull() }) { loss ->
            busy(null)
            if (!host.isCurrent(this)) return@background
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.sign_out_title)
                .setMessage((listOf(s(R.string.sign_out_text)) + ctx.lost(loss)).joinToString("\n\n"))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.sign_out) { _, _ -> leave(loss) }
                .show()
        }
    }

    /** [told] is what the user has agreed to lose. */
    private fun leave(told: Lorecue.Loss?) {
        // Something may have been started while the question was open. The player writes its position while unloading, on
        // the main thread and before anything is deleted
        lorecue.leaving = true
        PlaybackService.instance?.unload()
        busy(R.string.signing_out)
        host.background({
            val now = runCatching { lorecue.wouldLose() }.getOrNull()
            if (told != null && now != null && (now.positions > told.positions || now.reading && !told.reading)) {
                lorecue.leaving = false
                null
            } else runCatching { lorecue.signOut() }.isSuccess
        }) { ok ->
            busy(null)
            // Something was heard while the question was open. Send it, and ask again if that does not work
            if (ok == null) return@background signOut()
            if (!ok) host.toast(R.string.sign_out_failed)
            if (ok && host.isCurrent(this)) host.reset(SignInScreen(host)) else render()
        }
    }

    private companion object {
        val SKIPS = listOf(5, 10, 15, 20, 30, 45, 60)
    }
}

/** Libraries and fonts in the app with their licences. */
internal class LicencesScreen(host: Shell) : Screen(host) {
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.licences), { host.onBack() }))
        page.content.apply {
            add(ctx.text(s(R.string.licence_app), Type.LABEL), top = 4, bottom = 8)
            for ((name, licence) in PARTS) add(ctx.item(name, licence))
            add(ctx.heading(s(R.string.licence_texts)), top = 24, bottom = 2)
            for ((name, file) in TEXTS) add(ctx.item(name) { host.open(TextScreen(host, name, ctx.assets.open(file).bufferedReader().use { it.readText() })) })
        }
        add(page, MATCH, 0, weight = 1f)
    }

    private companion object {
        val PARTS = listOf(
            "AndroidX and Media3" to "Apache License 2.0",
            "Material Components for Android" to "Apache License 2.0",
            "OkHttp and Okio" to "Apache License 2.0",
            "Kotlin" to "Apache License 2.0",
            "Guava" to "Apache License 2.0",
            "Literata" to "SIL Open Font License 1.1",
            "OpenDyslexic" to "SIL Open Font License 1.1",
        )
        val TEXTS = listOf(
            "Apache License 2.0" to "licences/Apache-2.0.txt",
            "Literata, SIL Open Font License" to "fonts/Literata-OFL.txt",
            "OpenDyslexic, SIL Open Font License" to "fonts/OpenDyslexic-OFL.txt",
        )
    }
}

internal class TextScreen(host: Shell, title: String, text: String) : Screen(host) {
    override val view: View = ctx.column {
        add(ctx.topBar(title, { host.onBack() }))
        add(Page(ctx).apply { content.add(ctx.text(text, Type.SMALL)) }, MATCH, 0, weight = 1f)
    }
}

/** What the sync did, for finding out why a position is not where it should be. */
internal class LogScreen(host: Shell) : Screen(host) {
    private val page = Page(ctx)

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.log), { host.onBack() }))
        add(page, MATCH, 0, weight = 1f)
    }

    override fun onShow() = host.background({ lorecue.db.logLines() }) { lines ->
        page.content.removeAllViews()
        if (lines.isEmpty()) page.content.add(ctx.text(s(R.string.log_empty), color = R.color.ink_muted), top = 8)
        for (l in lines) {
            page.content.add(ctx.text(ctx.dayTime(l.at), Type.SMALL, R.color.ink_muted), top = 12)
            page.content.add(ctx.text(l.text, Type.LABEL), top = 1)
        }
    }
}
