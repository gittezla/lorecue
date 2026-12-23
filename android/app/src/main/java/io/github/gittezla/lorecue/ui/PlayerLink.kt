package io.github.gittezla.lorecue.ui

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.playback.PlaybackService

/**
 * Connects the screens with the playback service. Commands go through the MediaController, which starts the service
 * and keeps it alive. The state is read straight from the service, which runs in the same process.
 */
internal class PlayerLink(private val context: Context) {
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pending: (() -> Unit)? = null

    var onChange: () -> Unit = {}
    var onError: (String) -> Unit = {}

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = onChange()

        override fun onPlayerError(error: PlaybackException) {
            onError(service?.lastError ?: context.getString(R.string.play_stopped, error.errorCodeName))
        }
    }

    /** The service while a book is loaded. */
    val service: PlaybackService? get() = PlaybackService.instance?.takeIf { it.loaded }
    val book get() = service?.book

    /** Why this book last failed to load, otherwise null. */
    fun loadError(bookId: String): String? = PlaybackService.instance?.loadError(bookId)

    fun connect() {
        if (future != null) return
        val f = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        future = f
        f.addListener({
            if (future !== f) return@addListener
            val c = runCatching { f.get() }.getOrNull() ?: return@addListener
            controller = c
            c.addListener(listener)
            pending?.invoke()
            pending = null
            onChange()
        }, context.mainExecutor)
    }

    fun release() {
        controller?.removeListener(listener)
        controller = null
        pending = null
        future?.let { MediaController.releaseFuture(it) }
        future = null
    }

    /** Plays a book at the stored position or from [startAt]. */
    fun playBook(bookId: String, startAt: Double? = null, note: Note? = null) {
        val c = controller
        if (c == null) {
            pending = { playBook(bookId, startAt, note) }
            connect()
            return
        }
        val s = service
        if (s != null && s.book?.id == bookId) {
            if (startAt != null) s.seekBook(startAt, note ?: Note.SEEK)
        } else {
            val request = MediaItem.RequestMetadata.Builder().setExtras(PlaybackService.startExtras(startAt, note)).build()
            c.setMediaItem(MediaItem.Builder().setMediaId(bookId).setRequestMetadata(request).build())
            c.prepare()
        }
        c.play()
    }

    /** A request by voice, "Play Dracula on Lorecue". Without a match the last book goes on. */
    fun playSearch(query: String) {
        val c = controller
        if (c == null) {
            pending = { playSearch(query) }
            connect()
            return
        }
        c.setMediaItem(MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(query).build()).build())
        c.prepare()
        c.play()
    }

    fun pause() {
        val c = controller
        if (c == null) {
            // Right after the app was opened the connection is not there yet
            pending = { pause() }
            connect()
            return
        }
        c.pause()
    }

    fun toggle(bookId: String) {
        val s = service
        if (s != null && s.book?.id == bookId && s.wantsToPlay) pause() else playBook(bookId)
    }
}
