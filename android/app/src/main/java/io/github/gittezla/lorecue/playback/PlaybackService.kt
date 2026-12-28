@file:OptIn(UnstableApi::class)

package io.github.gittezla.lorecue.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.BookTimeline
import io.github.gittezla.lorecue.core.CarTree
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ProgressState
import io.github.gittezla.lorecue.core.SyncEvent
import io.github.gittezla.lorecue.download.Downloads
import io.github.gittezla.lorecue.download.present
import io.github.gittezla.lorecue.sync.SyncReason
import kotlin.math.abs

/**
 * Plays an audiobook (Media3) and provides the media session for notification, lock screen and Bluetooth buttons.
 * As a media library it also shows Android Auto the books ([CarTree]) for browsing, chapters and voice search.
 *
 * The player's position is the only truth on the phone. It goes to the [io.github.gittezla.lorecue.core.Recorder]
 * every 5 seconds and on every pause and jump. The other way round the player's position only changes through the
 * user or, while nothing plays, through a position taken over from the server ([seekSilently]).
 */
class PlaybackService : MediaLibraryService() {
    private lateinit var lorecue: Lorecue
    private lateinit var exo: ExoPlayer
    private var session: MediaLibrarySession? = null

    /** The session, for tests. */
    internal val librarySession get() = session
    private val main = Handler(Looper.getMainLooper())

    /** The loaded book. */
    @Volatile
    var book: Book? = null
        private set

    private val notSaved by lazy { getString(R.string.play_not_saved) }
    private val carTree by lazy { CarTree(carLabels()) }

    /** Between tapping play and the start (a short sync with the server). */
    var starting = false
        private set

    /** The last playback error in words, until something plays again. */
    var lastError: String? = null
        private set

    /** The book that last failed to load, and why. */
    @Volatile
    private var failedLoad: Pair<String, String>? = null

    /** When that was (elapsedRealtime). The play command queued behind it is not meant for the previous book. */
    @Volatile
    private var failedLoadAt = 0L

    /** Counts every request to play and every pause. Whoever paused in the meantime wants no sound after the sync. */
    private var playRequest = 0

    /** The loaded addresses are out of date (error, download finished): resolve them again before playing. */
    private var stale = false

    private var pausedAt = 0L
    private var silentTarget: Double? = null
    private var seekNote: Note? = null
    private var ticks = 0
    private var shownChapter: Double? = null
    private var carRefreshAt = 0L

    /** So many books are being loaded for the player. Only on the main thread. */
    private var loading = 0

    // Sleep timer: a time (elapsedRealtime) or a position in the book to stop at
    private var sleepAt = 0L
    private var sleepAtBookTime: Double? = null

    private val tick = object : Runnable {
        override fun run() {
            val b = book ?: return
            if (exo.isPlaying) {
                val at = position()
                keep { lorecue.recorder.onTick(b.id, at, b.duration) }
                if (++ticks % SYNC_EVERY_TICKS == 0) lorecue.sync.request(SyncReason.PLAYING)
                // A new chapter: the list of chapters in the car shows where you are
                val chapter = BookTimeline.chapterAt(b.chapters, at)?.start
                if (chapter != shownChapter) {
                    shownChapter = chapter
                    carChanged(CarTree.CHAPTERS)
                }
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    /** While paused there is no tick that makes up for a failed write. */
    private val saveAgain = Runnable { if (!exo.isPlaying) notePause() }

    /**
     * Writes through the recorder. With full storage playback goes on instead of crashing. The recorder knows what
     * is missing, and the next attempt makes up for it.
     */
    private fun keep(write: () -> Unit) {
        try {
            write()
            if (lastError == notSaved && lorecue.recorder.unwritten == null) lastError = null
        } catch (e: SQLiteException) {
            if (lastError != notSaved) lorecue.log("The position could not be stored (${e.javaClass.simpleName})")
            lastError = notSaved
            main.removeCallbacks(saveAgain)
            main.postDelayed(saveAgain, SAVE_AGAIN_MS)
        }
    }

    private val sleepCheck = object : Runnable {
        override fun run() {
            val bookTime = sleepAtBookTime
            val due = (sleepAt > 0 && SystemClock.elapsedRealtime() >= sleepAt) || (bookTime != null && position() >= bookTime - 0.3)
            if (due) {
                clearSleep()
                exo.pause()
                return
            }
            if (sleepAt > 0 || bookTime != null) main.postDelayed(this, 500)
        }
    }

    private val downloadsShown = HashMap<String, Boolean>()

    private val onDownload: (String) -> Unit = { id ->
        val done = lorecue.db.book(id)?.let { lorecue.downloads.info(it).state == Downloads.State.DONE } == true
        // Also during playback: from the next play on the audio then comes from the phone
        if (id == book?.id && done) stale = true
        // While downloading this comes every second, but the list in the car only changes at the start and at the end
        if (downloadsShown.put(id, done) != done) carChanged(CarTree.DOWNLOADED)
    }

    /** The server changed the loaded book (file replaced, new chapters): prepare it again before the next play. */
    private val onBookChanged: (String) -> Unit = { id ->
        if (book?.id == id) stale = true
        carChanged(CarTree.CHAPTERS)
    }

    private val onSyncEvent: (SyncEvent) -> Unit = { e ->
        // A position taken over from the server for the loaded book: move the player there too while nothing plays
        if (e is SyncEvent.Adopted && e.itemId == book?.id && e.itemId != lorecue.recorder.unwritten && !exo.playWhenReady) seekSilently(e.to)
    }

    override fun onCreate() {
        super.onCreate()
        lorecue = Lorecue.get(this)
        val dataSources = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(lorecue.api.media))
        exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources, ExactOffline()))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // Buffer 5 to 10 minutes when streaming instead of 50 seconds, so a short outage goes unnoticed. The library
            // limits audio to about 13 MB
            .setLoadControl(
                DefaultLoadControl.Builder().setBufferDurationsMsForStreaming(
                    BUFFER_MIN_MS, BUFFER_MAX_MS,
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                ).build(),
            )
            .build()
        exo.setPlaybackSpeed(lorecue.prefs.speed)
        exo.addListener(listener)

        val builder = MediaLibrarySession.Builder(this, BookPlayer(), callback)
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            builder.setSessionActivity(PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        session = builder.build()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.ic_notification) })
        lorecue.sync.addEventListener(onSyncEvent)
        lorecue.downloads.addListener(onDownload)
        lorecue.bookListeners.add(onBookChanged)
        instance = this
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /**
     * The play button ([ResumeReceiver]) starts this service in the foreground, and Android ends the app if there is no
     * notification a few seconds later. Usually Media3 shows one when playback begins. If loading takes longer, or
     * somebody pauses before that, a plain one steps in here.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        // Skipping in the notification of a paused book comes this way too and must not close the player
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON && (!loaded || asksToPlay(intent))) {
            // The time runs from the first press, further ones must not put it off
            if (!foregroundDue) main.postDelayed(foreground, FOREGROUND_MS)
            foregroundDue = true
        }
        return result
    }

    private fun asksToPlay(intent: Intent): Boolean =
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)?.keyCode in
            setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)

    /** [foreground] is waiting for its turn. */
    private var foregroundDue = false

    /** The plain notification is up, and the service waits for something to play. */
    private var placeholder = false

    private val foreground = object : Runnable {
        override fun run() {
            foregroundDue = false
            if (exo.isPlaying) return
            if (!placeholder) {
                if (inForeground()) return
                placeholder = true
                showPlaceholder()
            }
            if (wantsToPlay || loading > 0) {
                foregroundDue = true
                main.postDelayed(this, FOREGROUND_MS)
                return
            }
            placeholder = false
            if (loaded) {
                // Paused again before it began. The book stays, with the usual notification
                stopForeground(STOP_FOREGROUND_DETACH)
                triggerNotificationUpdate()
                return
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun inForeground(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) foregroundServiceType != 0
        else getSystemService(NotificationManager::class.java).activeNotifications.any {
            // The one of a paused book can still be there although the service is no longer in the foreground
            it.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID && it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
        }
    }.getOrDefault(false)

    private fun showPlaceholder() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(START_CHANNEL, getString(R.string.channel_start), NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, START_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.play_starting))
            .build()
        // The same number as Media3 uses, so that its notification replaces this one
        val id = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(id, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(id, note)
        } catch (e: IllegalStateException) {
            // Android 12 and newer refuse this if the service was not started in the foreground. Then it needs no notification either
            lorecue.log("No notification while loading (${e.javaClass.simpleName})")
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // While something is starting, Android still waits for the notification
        // The player still wants to play after its book was taken away, but an empty one has nothing left to do
        if (foregroundDue || starting || loading > 0 || exo.playWhenReady && exo.mediaItemCount > 0) return
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        lorecue.sync.removeEventListener(onSyncEvent)
        lorecue.downloads.removeListener(onDownload)
        lorecue.bookListeners.remove(onBookChanged)
        notePause()
        keep { lorecue.recorder.close() }
        lorecue.playingItem = null
        lorecue.sync.request(SyncReason.CLOSED)
        session?.release()
        session = null
        exo.release()
        super.onDestroy()
    }

    /** Why [itemId] last failed to load, otherwise null. */
    fun loadError(itemId: String): String? = failedLoad?.takeIf { it.first == itemId }?.second

    // ---- For the screens (same process) ----

    /** Is a book loaded? */
    val loaded get() = book != null && exo.mediaItemCount > 0
    val isPlaying get() = exo.isPlaying

    /** Playing or about to play (still loading or syncing). */
    val wantsToPlay get() = exo.playWhenReady || starting
    val speed get() = exo.playbackParameters.speed

    /** Position in the whole book, in seconds. */
    fun position(): Double {
        val b = book ?: return 0.0
        if (exo.mediaItemCount == 0) return 0.0
        return BookTimeline.global(b.tracks, exo.currentMediaItemIndex, exo.currentPosition).coerceIn(0.0, b.duration)
    }

    /** Jumps to a position in the book. Large jumps go into the history. */
    fun seekBook(time: Double, note: Note = Note.SEEK) {
        val b = book ?: return
        val spot = BookTimeline.locate(b.tracks, time.coerceIn(0.0, b.duration))
        seekNote = note
        exo.seekTo(spot.index, spot.positionMs)
    }

    fun jump(seconds: Int) = seekBook(position() + seconds)

    /**
     * Records the position of the loaded book, but only if the player really has it. While it is merely announced the
     * player is at 0, and that would replace the stored position.
     */
    private fun notePause() {
        if (exo.mediaItemCount > 0) book?.let { keep { lorecue.recorder.onPause(it.id, position(), it.duration) } }
    }

    /** Takes the book out of the player (signed out, download deleted). */
    fun unload() {
        cancelStart()
        notePause()
        keep { lorecue.recorder.close() }
        clearSleep()
        exo.stop()
        exo.clearMediaItems()
        stale = false
        lastError = null
        book = null
        lorecue.playingItem = null
    }

    fun setSpeed(speed: Float) {
        lorecue.prefs.speed = speed
        exo.setPlaybackSpeed(speed)
    }

    /** Sleep timer: pause in [minutes] minutes, 0 switches it off. */
    fun sleepIn(minutes: Int) {
        clearSleep()
        if (minutes > 0) {
            sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L
            main.post(sleepCheck)
        }
    }

    /** Sleep timer: pause at the end of the current chapter. */
    fun sleepAtChapterEnd() {
        val b = book ?: return
        clearSleep()
        val chapter = BookTimeline.chapterAt(b.chapters, position()) ?: return
        sleepAtBookTime = chapter.end
        main.post(sleepCheck)
    }

    /** Seconds left on the sleep timer, -1 for "end of chapter", null when off. */
    fun sleepRemaining(): Long? = when {
        sleepAtBookTime != null -> -1
        sleepAt > 0 -> ((sleepAt - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
        else -> null
    }

    private fun clearSleep() {
        sleepAt = 0
        sleepAtBookTime = null
        main.removeCallbacks(sleepCheck)
    }

    // ---- Playback ----

    /** Moves the player without counting it as a change on the phone, only for a position taken over from the server. */
    private fun seekSilently(time: Double) {
        val b = book ?: return
        if (exo.mediaItemCount == 0 || abs(position() - time) < 0.05) return
        val spot = BookTimeline.locate(b.tracks, time)
        silentTarget = time
        exo.seekTo(spot.index, spot.positionMs)
    }

    /**
     * Before every start, whether from the app, the notification or by Bluetooth: sync this book with the server for
     * at most [GATE_TIMEOUT_MS] and only then play. A position set elsewhere arrives before playback and never in the
     * middle of it.
     */
    private fun gatePlay(start: () -> Unit) {
        if (lorecue.leaving || !lorecue.sameAccount) return
        // The chosen book just failed to load: do not play the previous one instead
        if (failedLoadAt > 0 && SystemClock.elapsedRealtime() - failedLoadAt < FAILED_LOAD_MS) {
            failedLoadAt = 0
            return
        }
        val b = book
        if (b == null || exo.playWhenReady) {
            start()
            return
        }
        if (starting) return
        starting = true
        val request = ++playRequest
        var done = false
        val proceed = object : Runnable {
            override fun run() {
                if (done) return
                done = true
                main.removeCallbacks(this)
                if (request != playRequest) return
                if (book?.id != b.id) {
                    starting = false
                    return
                }
                lorecue.playingItem = b.id
                // A position taken over from the server that has not reached the player yet
                lorecue.db.progress(b.id)?.let { local -> if (!local.dirty && b.id != lorecue.recorder.unwritten && abs(local.time - position()) > 1.0) seekSilently(local.time) }
                val at = silentTarget ?: position()
                if (exo.playbackState == Player.STATE_ENDED || at >= b.duration - ProgressState.END_S) {
                    seekBook(0.0, Note.RESTARTED)
                } else {
                    rewindAfterPause(b, at)
                }
                lastError = null
                if (stale) {
                    reloadThen(b.id, request, start)
                    return
                }
                starting = false
                if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
                start()
            }
        }
        main.postDelayed(proceed, GATE_TIMEOUT_MS)
        lorecue.sync.checkBeforePlay(b.id) { proceed.run() }
    }

    /** Resolves the tracks again (downloaded file or server) and plays on at the stored position. */
    private fun reloadThen(bookId: String, request: Int, start: () -> Unit) {
        val future = load(bookId, null, null)
        future.addListener({
            // Paused in the meantime: the next play resolves them again
            if (request != playRequest) return@addListener
            starting = false
            val items = runCatching { future.get() }.getOrNull()
            if (items == null) {
                lorecue.playingItem = null
                lastError = loadError(bookId)
            } else if (book?.id == bookId) {
                stale = false
                exo.setMediaItems(items.mediaItems, items.startIndex, items.startPositionMs)
                exo.prepare()
                start()
            }
        }, { main.post(it) })
    }

    /** Paused while playing was still waiting for the sync or for loading: it is called off. */
    private fun cancelStart() {
        if (!starting) return
        playRequest++
        starting = false
        if (!exo.playWhenReady) lorecue.playingItem = null
    }

    /** Goes back a little after a longer pause, but not before the start of the chapter. */
    private fun rewindAfterPause(b: Book, at: Double) {
        if (pausedAt == 0L) return
        val paused = SystemClock.elapsedRealtime() - pausedAt
        val back = when {
            paused > 60 * 60_000L -> 30.0
            paused > 5 * 60_000L -> 15.0
            paused > 30_000L -> 5.0
            else -> return
        }
        val floor = BookTimeline.chapterAt(b.chapters, at)?.start ?: 0.0
        val to = (at - back).coerceAtLeast(floor)
        if (at - to >= 1.0) seekBook(to)
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val b = book ?: return
            main.removeCallbacks(tick)
            if (isPlaying) {
                // From here on the notification is the one of Media3
                placeholder = false
                lorecue.playingItem = b.id
                keep { lorecue.recorder.onPlay(b.id, position()) }
                main.postDelayed(tick, TICK_MS)
            } else {
                keep { lorecue.recorder.onPause(b.id, position(), b.duration) }
                pausedAt = SystemClock.elapsedRealtime()
                lorecue.sync.request(SyncReason.PAUSED)
                carChanged(CarTree.CONTINUE, CarTree.CHAPTERS)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) lorecue.playingItem = null
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                lorecue.playingItem = null
                clearSleep()
            }
            // The player stands still at the end of the book, buttons and notification would show it as playing otherwise
            if (playbackState == Player.STATE_ENDED && exo.playWhenReady) exo.playWhenReady = false
        }

        override fun onPlayerError(error: PlaybackException) {
            lorecue.log("Playback stopped with ${error.errorCodeName}")
            lastError = if (error.errorCode in 2000..2999 && !lorecue.api.loggedIn) getString(R.string.play_sign_in)
            else if (error.errorCode in 2000..2999) getString(R.string.play_unreachable) else getString(R.string.play_stopped, error.errorCodeName)
            stale = true
            // Do not go on by itself. Play prepares again and resumes at the position
            exo.playWhenReady = false
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) return
            val b = book ?: return
            // Only jumps within the loaded book, not loading itself
            if (oldPosition.mediaItem?.mediaId?.startsWith(b.id) != true || newPosition.mediaItem?.mediaId?.startsWith(b.id) != true) return
            // From here on exactly this position counts, going back after a pause would be wrong
            pausedAt = 0
            val from = BookTimeline.global(b.tracks, oldPosition.mediaItemIndex, oldPosition.positionMs)
            val to = BookTimeline.global(b.tracks, newPosition.mediaItemIndex, newPosition.positionMs)
            val silent = silentTarget
            silentTarget = null
            val note = seekNote ?: Note.SEEK
            seekNote = null
            if (silent != null && abs(silent - to) < 1.0) return
            keep { lorecue.recorder.onSeek(b.id, from, to, b.duration, note) }
            // While paused no further pause will start a sync
            if (!exo.isPlaying) lorecue.sync.request(SyncReason.SEEK)
            // "End of chapter" stays set as long as the jump stays in the chapter, also when going back after a pause
            if (sleepAtBookTime != null && BookTimeline.chapterAt(b.chapters, to)?.end != sleepAtBookTime) clearSleep()
        }
    }

    /**
     * The player as the media session sees it. Next and previous (also from Bluetooth and the notification) jump by
     * the chosen time instead of to the next file, and every play goes through [gatePlay].
     */
    private inner class BookPlayer : ForwardingPlayer(exo) {
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .build()

        override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
        override fun seekToNext() = jump(lorecue.prefs.jumpForward)
        override fun seekToNextMediaItem() = jump(lorecue.prefs.jumpForward)
        override fun seekForward() = jump(lorecue.prefs.jumpForward)
        override fun seekToPrevious() = jump(-lorecue.prefs.jumpBack)
        override fun seekToPreviousMediaItem() = jump(-lorecue.prefs.jumpBack)
        override fun seekBack() = jump(-lorecue.prefs.jumpBack)
        override fun getSeekForwardIncrement() = lorecue.prefs.jumpForward * 1000L
        override fun getSeekBackIncrement() = lorecue.prefs.jumpBack * 1000L
        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true
        override fun play() = gatePlay { super.play() }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) {
                gatePlay { super.setPlayWhenReady(true) }
            } else {
                cancelStart()
                super.setPlayWhenReady(false)
            }
        }

        override fun pause() {
            cancelStart()
            super.pause()
        }

        override fun stop() {
            cancelStart()
            super.stop()
        }
    }

    // ---- MediaSession ----

    private val callback = object : MediaLibrarySession.Callback {
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            val first = mediaItems.firstOrNull()
            val extras = first?.requestMetadata?.extras
            val startAt = extras?.takeIf { it.containsKey(EXTRA_START_AT) }?.getDouble(EXTRA_START_AT)
            val picked = CarTree.play(first?.mediaId.orEmpty())
            // Without an id the request comes from voice control ("Play ... on Lorecue")
            val query = if (picked == null) first?.requestMetadata?.searchQuery.orEmpty() else null
            return load(picked?.bookId.orEmpty(), startAt, extras?.getString(EXTRA_NOTE)?.let(Note::of), picked?.chapter, query)
        }

        /** Play by Bluetooth or notification while the app is not running: the last heard book. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaItemsWithStartPosition> = load(lorecue.prefs.lastBookId, null, null, announceOnly = !isForPlayback)

        // ---- Media library for Android Auto ----

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
            refreshForCar()
            // Books and folders as a list with covers, not as tiles
            val style = Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }
            val root = CarTree.Node(CarTree.ROOT, getString(R.string.app_name))
            return onIo { LibraryResult.ofItem(entry(root), LibraryParams.Builder().setExtras(style).build()) }
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = onIo {
            val nodes = carTree.children(parentId, carData(withChapters = parentId == CarTree.CHAPTERS))
            if (nodes == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItemList(page(nodes, page, pageSize).map(::entry), params)
        }

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = onIo {
            val data = carData(withChapters = false)
            val node = carTree.folder(mediaId, data)
                ?: CarTree.play(mediaId)?.let { pick -> data.books.firstOrNull { it.id == pick.bookId }?.let { carTree.book(it, data) } }
            if (node == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItem(entry(node), null)
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> = onIo {
            val found = CarTree.search(carData(withChapters = false).books, query).size
            main.post { session.notifySearchResultChanged(browser, query, found, params) }
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = onIo {
            val data = carData(withChapters = false)
            val nodes = CarTree.search(data.books, query).map { carTree.book(it, data) }
            LibraryResult.ofItemList(page(nodes, page, pageSize).map(::entry), params)
        }
    }

    private fun carLabels() = CarTree.Labels(
        app = getString(R.string.app_name),
        continueListening = getString(R.string.continue_listening),
        chapters = getString(R.string.chapters),
        downloaded = getString(R.string.downloaded),
        library = getString(R.string.library),
        all = getString(R.string.all_books),
        series = getString(R.string.series),
        authors = getString(R.string.authors),
        finished = getString(R.string.finished),
        youAreHere = getString(R.string.you_are_here),
        left = { getString(R.string.time_left, it) },
        books = { resources.getQuantityString(R.plurals.books, it, it) },
        chapter = { getString(R.string.chapter_number, it) },
    )

    /** Works on a background thread and returns the result as a future. */
    private fun <T : Any> onIo(block: () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        val result = SettableFuture.create<LibraryResult<T>>()
        lorecue.io.execute {
            result.set(runCatching(block).getOrElse {
                lorecue.log("The list for the car failed (${it.javaClass.simpleName})")
                LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
            })
        }
        return result
    }

    private fun <T> page(all: List<T>, page: Int, pageSize: Int): List<T> {
        if (page < 0 || pageSize <= 0) return all
        val from = page.toLong() * pageSize
        if (from >= all.size) return emptyList()
        return all.subList(from.toInt(), minOf(all.size.toLong(), from + pageSize).toInt())
    }

    /** A snapshot for the lists in the car. Blocks (database, for the chapters the server if needed). */
    private fun carData(withChapters: Boolean): CarTree.Data {
        val books = lorecue.db.books(lorecue.prefs.libraryId)
        val progress = lorecue.db.allProgress().associateBy { it.itemId }
        val downloaded = lorecue.downloads.completeIds()
        val currentId = book?.id ?: lorecue.prefs.lastBookId
        var current = currentId.takeIf { it.isNotEmpty() }?.let { lorecue.db.book(it) }
        if (withChapters && current != null && !current.hasDetail) current = runCatching { lorecue.refreshBook(current.id) }.getOrDefault(current)
        return CarTree.Data(books, progress, downloaded, current, lorecue.prefs.setAside)
    }

    /** An entry of the media library as Media3 and Android Auto expect it. */
    private fun entry(n: CarTree.Node): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(n.title)
            .setIsPlayable(n.playable)
            .setIsBrowsable(!n.playable)
            .setMediaType(if (n.playable) MediaMetadata.MEDIA_TYPE_AUDIO_BOOK else MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
        if (n.subtitle.isNotEmpty()) meta.setSubtitle(n.subtitle).setArtist(n.subtitle)
        n.coverOf?.let { meta.setArtworkUri(CoverProvider.uri(this, it)) }
        n.progress?.let { p ->
            // Progress bar at the book
            meta.setExtras(Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_COMPLETION_STATUS,
                    when {
                        p >= 1.0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                        p > 0.0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                        else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                    },
                )
                putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, p)
            })
        }
        return MediaItem.Builder().setMediaId(n.id).setMediaMetadata(meta.build()).build()
    }

    /** Tells the car that lists changed. Only on the main thread. */
    private fun carChanged(vararg parents: String) {
        val s = session ?: return
        parents.forEach { s.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
    }

    /** The car connects: sync positions and refresh an older list of books. */
    private fun refreshForCar() {
        val now = SystemClock.elapsedRealtime()
        if (!lorecue.api.loggedIn || (carRefreshAt > 0 && now - carRefreshAt < 60_000)) return
        carRefreshAt = now
        lorecue.sync.request(SyncReason.CAR)
        if (System.currentTimeMillis() - lorecue.prefs.libraryLoadedAt < CAR_LIBRARY_MAX_AGE_MS) return
        lorecue.io.execute {
            if (runCatching { lorecue.refreshLibrary() }.isSuccess) {
                main.post { carChanged(CarTree.CONTINUE, CarTree.DOWNLOADED, CarTree.ALL, CarTree.SERIES, CarTree.AUTHORS) }
            }
        }
    }

    /**
     * Loads a book: tracks from the database or the server, starting at the stored position, at [startAt] or at the
     * beginning of [chapter]. Without [requestedId] the search for [query] decides (voice control), and without a hit
     * the last heard book plays. [announceOnly] means that Android only asks what it could resume, nothing changes then.
     */
    private fun load(
        requestedId: String,
        startAt: Double?,
        note: Note?,
        chapter: Int? = null,
        query: String? = null,
        announceOnly: Boolean = false,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        val result = SettableFuture.create<MediaItemsWithStartPosition>()
        if (!announceOnly) {
            loading++
            result.addListener({ loading-- }, { main.post(it) })
        }
        val account = lorecue.round
        lorecue.playIo.execute {
            try {
                check(!lorecue.leaving) { "somebody is signing out" }
                val bookId = requestedId.ifEmpty {
                    val found = query?.takeIf { it.isNotBlank() }?.let { CarTree.search(lorecue.db.books(lorecue.prefs.libraryId), it).firstOrNull()?.id }
                    found ?: lorecue.prefs.lastBookId
                }
                if (bookId.isEmpty()) throw IllegalStateException("no book chosen")
                val b = lorecue.db.book(bookId)?.takeIf { it.hasDetail } ?: lorecue.refreshBook(bookId)
                val complete = lorecue.db.files(bookId).filter { it.complete && it.present() }.associate { it.ino to it.path }
                // Through our own provider, so that the car can read the cover too
                val meta = MediaMetadata.Builder()
                    .setTitle(b.title).setArtist(b.author).setAlbumTitle(b.title).setArtworkUri(CoverProvider.uri(this, bookId))
                    .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
                    .build()
                val items = b.tracks.map { t ->
                    val uri = complete[t.ino]?.let { Uri.fromFile(java.io.File(it)) } ?: lorecue.api.fileUrl(bookId, t.ino).toUri()
                    MediaItem.Builder().setMediaId("$bookId/${t.index}").setUri(uri).setMediaMetadata(meta).build()
                }
                val stored = lorecue.db.progress(bookId)
                if (announceOnly) {
                    val spot = BookTimeline.locate(b.tracks, (stored?.time ?: 0.0).coerceIn(0.0, b.duration))
                    result.set(MediaItemsWithStartPosition(items, spot.index, spot.positionMs))
                    return@execute
                }
                val chapterStart = chapter?.let { b.chapters.getOrNull(it)?.start }
                val target = chapterStart ?: startAt
                val targetNote = if (chapterStart != null) Note.CHAPTER else note
                main.post {
                    // Signed out while this was reading. The book belongs to the old account
                    if (lorecue.leaving || account != lorecue.round) {
                        result.setException(IllegalStateException("signed out"))
                        return@post
                    }
                    val same = book?.id == bookId && exo.mediaItemCount > 0
                    if (book?.id != bookId) {
                        notePause()
                        keep { lorecue.recorder.close() }
                        clearSleep()
                        pausedAt = 0
                    }
                    // If the same book is playing already, the player's position counts and not the stored one
                    val storedTime = if (same) position() else stored?.time ?: 0.0
                    if (target != null && abs(target - storedTime) > 0.5) {
                        keep { lorecue.recorder.onSeek(bookId, storedTime, target, b.duration, targetNote ?: Note.SEEK) }
                    }
                    val spot = BookTimeline.locate(b.tracks, (target ?: storedTime).coerceIn(0.0, b.duration))
                    book = b
                    failedLoad = null
                    failedLoadAt = 0
                    silentTarget = null
                    // If something is playing, the new book plays right on: protect its position from now on
                    if (exo.playWhenReady) lorecue.playingItem = bookId
                    lorecue.prefs.lastBookId = bookId
                    result.set(MediaItemsWithStartPosition(items, spot.index, spot.positionMs))
                    carChanged(CarTree.CONTINUE, CarTree.CHAPTERS)
                }
            } catch (e: Exception) {
                lorecue.log("The book could not be loaded, ${e.message}")
                if (!announceOnly) {
                    val known = runCatching { lorecue.db.book(requestedId)?.hasDetail }.getOrNull() == true
                    failedLoad = requestedId to getString(if (known) R.string.play_load_failed else R.string.play_first_time)
                    failedLoadAt = SystemClock.elapsedRealtime()
                }
                result.setException(e)
            }
        }
        return result
    }

    companion object {
        const val EXTRA_START_AT = "lorecue.startAt"
        const val EXTRA_NOTE = "lorecue.note"
        private const val TICK_MS = 5000L
        private const val SYNC_EVERY_TICKS = 12
        private const val GATE_TIMEOUT_MS = 3000L
        private const val FAILED_LOAD_MS = 2000L
        private const val SAVE_AGAIN_MS = 30_000L

        /** Android gives a service that was started in the foreground five seconds for its notification. */
        private const val FOREGROUND_MS = 3500L
        private const val START_CHANNEL = "start"

        private const val BUFFER_MIN_MS = 5 * 60_000
        private const val BUFFER_MAX_MS = 10 * 60_000
        private const val CAR_LIBRARY_MAX_AGE_MS = 30 * 60_000L

        /** The running service, for the screens in the same process. */
        @Volatile
        var instance: PlaybackService? = null
            private set

        fun startExtras(startAt: Double?, note: Note?) = Bundle().apply {
            if (startAt != null) putDouble(EXTRA_START_AT, startAt)
            if (note != null) putString(EXTRA_NOTE, note.key)
        }
    }
}

/**
 * Exact jumps in downloaded MP3 files. By default the player trusts the rough table at the start of the file and can
 * be minutes off, which would show in the text while reading along. The exact way reads the file, so it is only used
 * when the file is on the phone.
 */
private class ExactOffline : ExtractorsFactory {
    private val normal = DefaultExtractorsFactory()
    private val exact = DefaultExtractorsFactory().setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)

    override fun createExtractors(): Array<Extractor> = normal.createExtractors()

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        (if (uri.scheme == "file") exact else normal).createExtractors(uri, responseHeaders)
}
