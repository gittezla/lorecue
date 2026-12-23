package io.github.gittezla.lorecue.ui

import android.text.format.Formatter
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.isEmpty
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.gittezla.lorecue.MainActivity
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.data.ServerBackup
import io.github.gittezla.lorecue.data.Theme
import io.github.gittezla.lorecue.net.Address
import io.github.gittezla.lorecue.playback.PlaybackService
import io.github.gittezla.lorecue.sync.SyncReason

internal class SettingsScreen(host: Shell) : Screen(host) {
    override val route = "settings"

    private val page = Page(ctx)
    private var used = ""

    override val view: View = ctx.column {
        add(ctx.topBar(s(R.string.settings), { host.onBack() }))
        add(page, MATCH, 0, weight = 1f)
    }

    override fun onShow() {
        render()
        measure()
    }

    override fun onStatusChanged() = render()

    override fun onDataChanged() = measure()

    private fun measure() = host.background({ lorecue.downloads.usedBytes() + lorecue.read.usedBytes() }) {
        used = Formatter.formatShortFileSize(ctx, it)
        render()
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
                section(
                    R.string.lore_server,
                    ctx.item(address(prefs.loreUrl), s(if (prefs.canAsk) R.string.lore_server_can_ask else R.string.lore_server_cannot_ask), lock(prefs.loreUrl)) { host.open(LoreServerScreen(host)) },
                    ctx.item(s(R.string.backup_now), if (at > 0) s(R.string.backup_last, ctx.dayTime(at)) else s(R.string.backup_none)) { backUp() },
                    ctx.item(s(R.string.lore_server_remove)) { removeLoreServer() },
                )
            } else section(R.string.lore_server, ctx.item(s(R.string.lore_server_set_up), s(R.string.lore_server_intro), color = R.color.accent) { host.open(LoreServerScreen(host)) })

            section(R.string.appearance, ctx.item(s(R.string.theme), value = s(themeName(prefs.theme))) { chooseTheme() })
            section(
                R.string.playback,
                ctx.item(s(R.string.skip_back_by), value = n(R.plurals.seconds, prefs.jumpBack)) { chooseSkip(R.string.skip_back_by, prefs.jumpBack) { prefs.jumpBack = it } },
                ctx.item(s(R.string.skip_forward_by), value = n(R.plurals.seconds, prefs.jumpForward)) { chooseSkip(R.string.skip_forward_by, prefs.jumpForward) { prefs.jumpForward = it } },
            )
            section(
                R.string.storage,
                ctx.item(s(R.string.storage_used), s(R.string.storage_hint), value = used),
                ctx.item(s(R.string.storage_clear)) { clearStorage() },
            )
            section(
                R.string.about,
                ctx.item(s(R.string.app_name), s(R.string.about_text), value = lorecue.version),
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

    private fun backUp() = host.background({ lorecue.backup.run() }) { result ->
        host.toast(
            when (result) {
                ServerBackup.Result.SAVED -> R.string.backup_saved
                ServerBackup.Result.UNCHANGED -> R.string.backup_unchanged
                ServerBackup.Result.EMPTY -> R.string.backup_empty
                ServerBackup.Result.OFFER -> R.string.backup_answer_first
                ServerBackup.Result.OFFLINE -> R.string.backup_offline
                ServerBackup.Result.TOO_LARGE -> R.string.backup_too_large
                ServerBackup.Result.FAILED -> R.string.backup_failed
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
                host.background({
                    lorecue.downloads.deleteAll()
                    lorecue.read.all().forEach { lorecue.read.drop(it.key) }
                }) { measure() }
            }
            .show()
    }

    /** Signing out deletes positions, bookmarks and questions, so back them up first and say what would be lost. */
    private fun signOut() = host.background({ lorecue.secureReading() }) { safe ->
        val lost = listOfNotNull(
            lorecue.sync.status.pending.takeIf { it > 0 }?.let { n(R.plurals.sign_out_pending, it) },
            if (safe) null else s(R.string.sign_out_reading),
        )
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.sign_out_title)
            .setMessage((listOf(s(R.string.sign_out_text)) + lost).joinToString("\n\n"))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.sign_out) { _, _ ->
                // The player still writes its position while unloading, on the main thread and before anything is deleted
                PlaybackService.instance?.unload()
                host.background({ lorecue.signOut() }) { host.reset(SignInScreen(host)) }
            }
            .show()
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
