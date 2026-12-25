package io.github.gittezla.lorecue.playback

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.download.Downloads

/**
 * Takes the play button (headphones, lock screen) while the playback service is not running and starts it. The service
 * then resumes the last heard book in `onPlaybackResumption`. If there is nothing to play it must not start in the
 * foreground: without playback the notification would never come, and Android would end the app.
 */
@OptIn(UnstableApi::class)
class ResumeReceiver : MediaButtonReceiver() {
    public override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean {
        val lorecue = Lorecue.get(context)
        if (lorecue.leaving) return false
        val id = lorecue.prefs.lastBookId.ifEmpty { return false }
        val book = lorecue.db.book(id)?.takeIf { it.hasDetail } ?: return false
        return lorecue.api.loggedIn || lorecue.downloads.info(book).state == Downloads.State.DONE
    }
}
