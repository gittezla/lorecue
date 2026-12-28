package io.github.gittezla.lorecue

import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.ListenableFuture
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.CarTree
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.Track
import io.github.gittezla.lorecue.playback.CoverProvider
import io.github.gittezla.lorecue.playback.PlaybackService
import io.github.gittezla.lorecue.playback.ResumeReceiver
import io.github.gittezla.lorecue.ui.BookScreen
import io.github.gittezla.lorecue.ui.PlayerLink
import java.io.FileNotFoundException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * The playback service as Android Auto uses it, connecting, browsing, searching, picking a chapter and asking for a
 * book by voice. It runs without a device over a real MediaBrowser of Media3. No sound is played, this is about the
 * lists and the chosen position.
 */
@RunWith(RobolectricTestRunner::class)
class CarServiceTest {
    private lateinit var context: Context
    private lateinit var lorecue: Lorecue
    private lateinit var service: ServiceController<PlaybackService>
    private lateinit var browser: MediaBrowser

    @Before
    fun setUp() {
        TestKeyStore.install()
        forget()
        context = ApplicationProvider.getApplicationContext()
        lorecue = Lorecue.get(context)
        lorecue.prefs.serverUrl = "http://127.0.0.1:9"
        fun book(id: String, title: String, author: String, series: String, chapters: Int): Book {
            val duration = chapters * 600.0
            return Book(
                id, "lib", title, author, "", series, duration, 0,
                // Two files, so that a position can be in the second one
                tracks = listOf(Track(0, "a-$id", 0.0, duration / 2, "audio/mpeg", ".mp3", 1000), Track(1, "b-$id", duration / 2, duration / 2, "audio/mpeg", ".mp3", 1000)),
                chapters = (0 until chapters).map { Chapter(it * 600.0, (it + 1) * 600.0, "Part ${it + 1}") },
            )
        }
        val books = listOf(
            book("one", "Sample One, The Long Way", "Anna Example", "Samples #1", 10),
            book("two", "Sample Two, No Detour", "Ben Pattern", "", 6),
            book("three", "Sample Three, Short and Sweet", "Clara Test", "Samples #2", 4),
        )
        lorecue.prefs.libraryId = "lib"
        lorecue.db.saveLibrary("lib", books)
        books.forEach { lorecue.db.saveBook(it) }
        lorecue.db.record("one", 1500.0, 6000.0, System.currentTimeMillis(), null)
        lorecue.prefs.lastBookId = "one"

        service = Robolectric.buildService(PlaybackService::class.java).create()
        val session = service.get().librarySession
        assertNotNull(session)
        browser = await(MediaBrowser.Builder(context, session!!.token).buildAsync())
    }

    @After
    fun tearDown() {
        browser.release()
        shadowOf(Looper.getMainLooper()).idle()
        service.destroy()
        forget()
    }

    /** The app keeps its graph in a static field, and every test has a new context. */
    private fun forget() {
        Lorecue::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun <T> await(future: ListenableFuture<T>): T {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            if (future.isDone) return future.get()
            Thread.sleep(10)
        }
        throw AssertionError("No answer from the service")
    }

    /** Until [done] is true. Loading happens in the background and comes back over the main thread. */
    private fun settle(done: () -> Boolean) {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("The service did not get there")
    }

    private fun children(parent: String) = await(browser.getChildren(parent, 0, 200, null)).value!!

    @Test
    fun rootAndTabs() {
        val root = await(browser.getLibraryRoot(null))
        assertEquals(CarTree.ROOT, root.value!!.mediaId)
        assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM, root.params!!.extras.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE))
        val tabs = children(CarTree.ROOT)
        assertEquals(listOf("Continue listening", "Chapters", "Downloaded", "Library"), tabs.map { it.mediaMetadata.title.toString() })
        assertTrue(tabs.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
    }

    @Test
    fun booksWithCoverAndProgress() {
        val current = children(CarTree.CONTINUE)
        assertEquals(listOf("one"), current.map { it.mediaId })
        val meta = current[0].mediaMetadata
        assertEquals("Sample One, The Long Way", meta.title.toString())
        assertEquals("Anna Example · 1 h 15 min left", meta.artist.toString())
        assertEquals(true, meta.isPlayable)
        assertEquals(CoverProvider.uri(context, "one"), meta.artworkUri)
        assertEquals("content", meta.artworkUri!!.scheme)
        assertEquals(MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED, meta.extras!!.getInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS))
        assertEquals(0.25, meta.extras!!.getDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE), 0.001)

        assertEquals(listOf("one", "three", "two"), children(CarTree.ALL).map { it.mediaId })
        assertEquals(emptyList<String>(), children(CarTree.DOWNLOADED).map { it.mediaId })
        assertEquals(listOf("Samples"), children(CarTree.SERIES).map { it.mediaMetadata.title.toString() })
    }

    @Test
    fun chaptersOfLastBook() {
        val chapters = children(CarTree.CHAPTERS)
        assertEquals(10, chapters.size)
        assertEquals("one/chapter/2", chapters[2].mediaId)
        assertEquals("20:00 · You are here", chapters[2].mediaMetadata.artist.toString())
    }

    @Test
    fun coverProviderServesOnlyCovers() {
        val uri = CoverProvider.uri(context, "one")
        Robolectric.setupContentProvider(CoverProvider::class.java, uri.authority)
        lorecue.covers.file("one").writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(listOf<Byte>(1, 2, 3, 4), context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }.toList())
        assertEquals("image/jpeg", context.contentResolver.getType(uri))
        fun refused(open: () -> Any?) = assertTrue(runCatching(open).exceptionOrNull() is FileNotFoundException)
        // No picture and no server, writing, foreign paths
        refused { context.contentResolver.openInputStream(CoverProvider.uri(context, "two")) }
        refused { context.contentResolver.openOutputStream(uri) }
        refused { context.contentResolver.openInputStream(uri.buildUpon().appendPath("x").build()) }
        refused { context.contentResolver.openInputStream(CoverProvider.uri(context, "..")) }
        refused { context.contentResolver.openInputStream(CoverProvider.uri(context, "a.jpg")) }
    }

    @Test
    fun search() {
        await(browser.search("no detour", null))
        val found = await(browser.getSearchResult("no detour", 0, 50, null)).value!!
        assertEquals("two", found.first().mediaId)
    }

    @Test
    fun pickChapterStartsThere() {
        // Chapter 7 starts at 3600 s, which is in the second file (from 3000 s)
        browser.setMediaItem(MediaItem.Builder().setMediaId(CarTree.chapterId("one", 6)).build())
        val s = service.get()
        settle { s.book?.id == "one" && s.loaded }
        assertEquals(3600.0, s.position(), 0.5)
        assertEquals(3600.0, lorecue.db.progress("one")!!.time, 0.5)
        val jump = lorecue.db.history("one").first { it.fromTime != null }
        assertEquals(Note.CHAPTER, jump.note)
        assertEquals(1500.0, jump.fromTime!!, 0.5)
    }

    @Test
    fun pickBookContinuesAtStoredTime() {
        browser.setMediaItem(MediaItem.Builder().setMediaId("one").build())
        val s = service.get()
        settle { s.book?.id == "one" && s.loaded }
        assertEquals(1500.0, s.position(), 0.5)
        assertTrue(lorecue.db.history("one").none { it.fromTime != null })
    }

    /** After a restart Android only asks what could be resumed. That must not change the position. */
    @Test
    fun offeringToResumeKeepsTheStoredTime() {
        val s = service.get()
        val session = s.librarySession!!
        val callback = PlaybackService::class.java.getDeclaredField("callback").apply { isAccessible = true }
            .get(s) as androidx.media3.session.MediaLibraryService.MediaLibrarySession.Callback
        val controller = session.connectedControllers.first()
        val offer = await(callback.onPlaybackResumption(session, controller, false))
        assertEquals(1500_000L, offer.startPositionMs)
        assertEquals(null, s.book)
        // Announced for playing, but the player does not have it yet. Closing must not store position 0
        await(callback.onPlaybackResumption(session, controller, true))
        assertEquals("one", s.book?.id)
        assertTrue(!s.loaded)
        s.unload()
        assertEquals(1500.0, lorecue.db.progress("one")!!.time, 0.5)
    }

    /** The play button without a running service. It only starts if something can really play. */
    @Test
    fun resumeReceiverStartsOnlyWithSomethingToPlay() {
        val receiver = ResumeReceiver()
        val intent = android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON)
        assertTrue("neither signed in nor downloaded", !receiver.shouldStartForegroundService(context, intent))
        listOf("a-one" to 0, "b-one" to 1).forEach { (ino, i) ->
            lorecue.db.saveFile(io.github.gittezla.lorecue.data.FileRow("one", ino, i, 1000, 1000, true, java.io.File(context.filesDir, ino).path))
        }
        assertTrue("noted, but the files are gone", !receiver.shouldStartForegroundService(context, intent))
        listOf("a-one", "b-one").forEach { java.io.File(context.filesDir, it).writeBytes(ByteArray(1000)) }
        assertTrue(receiver.shouldStartForegroundService(context, intent))
        lorecue.prefs.lastBookId = ""
        assertTrue(!receiver.shouldStartForegroundService(context, intent))
        val found = context.packageManager.queryBroadcastReceivers(intent.setPackage(context.packageName), 0)
        assertEquals(listOf(ResumeReceiver::class.java.name), found.map { it.activityInfo.name })
    }

    @Test
    fun sleepTimerAtChapterEndSurvivesSmallJumps() {
        browser.setMediaItem(MediaItem.Builder().setMediaId("one").build())
        val s = service.get()
        settle { s.book?.id == "one" && s.loaded }
        // 1500 s is in chapter 3 (1200 to 1800 s)
        s.sleepAtChapterEnd()
        assertEquals(-1L, s.sleepRemaining())
        s.jump(-30)
        settle { s.position() < 1480 }
        assertEquals("it goes on within the chapter", -1L, s.sleepRemaining())
        s.seekBook(2000.0)
        settle { s.position() > 1900 }
        assertEquals("off in another chapter", null, s.sleepRemaining())
    }

    // ---- Playing, pausing and seeking ----

    private fun loaded(id: String = "one"): PlaybackService {
        browser.setMediaItem(MediaItem.Builder().setMediaId(id).build())
        val s = service.get()
        settle { s.book?.id == id && s.loaded }
        return s
    }

    private fun field(name: String) = PlaybackService::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** Until the sync before playing is done and the player is meant to run. */
    private fun play(s: PlaybackService) {
        browser.play()
        settle { !s.starting && s.wantsToPlay }
    }

    /** Whoever leaves the app and opens the page of the book again sees it playing and can pause it there. */
    @Test
    fun theBookPageFollowsThePlayback(): Unit = ScreenRig(signedIn = false).use { rig ->
        val s = loaded()
        play(s)
        PlayerLink::class.java.getDeclaredField("controller").apply { isAccessible = true }.set(rig.shell.player, browser)
        val screen = rig.open { BookScreen(it, "one") }
        fun has(start: String) = rig.texts().any { it.startsWith(start) }
        assertTrue("Pause" in rig.texts() && "Continue listening" !in rig.texts())
        assertTrue(has("Part 3 \u00b7 25:0"))
        s.seekBook(1900.0)
        settle { s.position() > 1890 }
        screen.onTick()
        assertTrue(rig.texts().toString(), has("Part 4 \u00b7 31:4"))
        rig.tap("Pause")
        settle { !s.wantsToPlay }
        screen.onTick()
        assertTrue("Continue listening" in rig.texts())
    }

    /** As if it had been paused two hours ago. */
    private fun pausedLongAgo(s: PlaybackService) {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofHours(3))
        field("pausedAt").setLong(s, android.os.SystemClock.elapsedRealtime() - 2 * 3_600_000L)
    }

    @Test
    fun longPauseRewindsButNotAfterASeek() {
        val s = loaded()
        pausedLongAgo(s)
        play(s)
        assertEquals("30 seconds back after a long pause", 1470.0, s.position(), 1.0)
        browser.pause()
        settle { !s.wantsToPlay }

        // Moved while paused. It starts right there and not before
        pausedLongAgo(s)
        s.seekBook(2000.0)
        settle { s.position() > 1990 }
        play(s)
        assertEquals(2000.0, s.position(), 1.0)
    }

    /** Six seconds before the end the book counts as finished, and playing starts it over. */
    @Test
    fun playingAFinishedBookStartsOver() {
        lorecue.db.record("two", 3594.0, 3600.0, System.currentTimeMillis(), null)
        val s = loaded("two")
        assertEquals(3594.0, s.position(), 0.5)
        play(s)
        assertEquals(0.0, s.position(), 1.0)
        assertEquals(0.0, lorecue.db.progress("two")!!.time, 1.0)
    }

    /** Paused while the sync before playing is still running. It stays quiet. */
    @Test
    fun pausingWhileItIsStartingKeepsItQuiet() {
        val s = loaded()
        // Signed in with made-up tokens, so that it really syncs. The server does not answer
        lorecue.prefs.userId = "u1"
        lorecue.api.javaClass.getDeclaredField("cached").apply { isAccessible = true }.set(lorecue.api, io.github.gittezla.lorecue.net.Tokens("a", "b", "u1", "sam"))
        val player = s.librarySession!!.player
        player.play()
        assertTrue(s.starting)
        player.pause()
        assertTrue(!s.starting && !s.wantsToPlay)
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250))
            Thread.sleep(10)
        }
        assertTrue(!s.wantsToPlay)
        // After that it starts as usual
        play(s)
    }

    /** A new book without a network. The one before must not play instead, and the player says why. */
    @Test
    fun anUnknownBookWithoutNetworkDoesNotPlayTheOldOne() {
        val s = loaded()
        lorecue.db.saveLibrary("lib", lorecue.db.books("lib") + Book("four", "lib", "Sample Four", "Anna Example", "", "", 3600.0, 0))
        browser.setMediaItem(MediaItem.Builder().setMediaId("four").build())
        browser.prepare()
        browser.play()
        settle { s.loadError("four") != null }
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            Thread.sleep(10)
        }
        assertTrue(!s.wantsToPlay)
        assertEquals("one", s.book?.id)
        assertEquals(null, s.loadError("one"))
        assertEquals("one", lorecue.prefs.lastBookId)
    }

    /** If a downloaded file is gone, the sound comes from the server. */
    @Test
    fun aMissingDownloadIsStreamed() {
        val there = java.io.File(context.filesDir, "b-one.mp3").apply { writeBytes(ByteArray(1000)) }
        lorecue.db.saveFile(io.github.gittezla.lorecue.data.FileRow("one", "a-one", 0, 1000, 1000, true, "/x/missing"))
        lorecue.db.saveFile(io.github.gittezla.lorecue.data.FileRow("one", "b-one", 1, 1000, 1000, true, there.path))
        val s = loaded()
        val exo = field("exo").get(s) as androidx.media3.exoplayer.ExoPlayer
        val schemes = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it).localConfiguration!!.uri.scheme }
        assertEquals(listOf("http", "file"), schemes)
    }

    @Test
    fun voiceRequestFindsBook() {
        val request = MediaItem.RequestMetadata.Builder().setSearchQuery("short and sweet").build()
        browser.setMediaItem(MediaItem.Builder().setRequestMetadata(request).build())
        val s = service.get()
        settle { s.book?.id == "three" && s.loaded }
        assertEquals("three", lorecue.prefs.lastBookId)
    }

    @Test
    fun voiceRequestWithoutMatchPlaysLastBook() {
        val request = MediaItem.RequestMetadata.Builder().setSearchQuery("nothing like this").build()
        browser.setMediaItem(MediaItem.Builder().setRequestMetadata(request).build())
        val s = service.get()
        settle { s.book?.id == "one" && s.loaded }
        assertEquals(1500.0, s.position(), 0.5)
    }

    /** The last positions did not fit into the storage. The old one in the database must not move the player back. */
    @Test
    fun aFullStorageDoesNotTakeThePlaceBack() {
        val s = loaded()
        lorecue.db.commitSynced("one", lorecue.db.progress("one")!!.version, io.github.gittezla.lorecue.core.ServerProgress(1500.0, 6000.0, 1, false))
        io.github.gittezla.lorecue.core.Recorder::class.java.getDeclaredField("unwritten").apply { isAccessible = true }.set(lorecue.recorder, "one")
        // As if it had played up to 1700 s without being able to store that
        field("silentTarget").set(s, 1700.0)
        (field("exo").get(s) as androidx.media3.exoplayer.ExoPlayer).seekTo(0, 1_700_000)
        settle { s.position() > 1690 }
        assertEquals(1500.0, lorecue.db.progress("one")!!.time, 0.5)
        play(s)
        assertEquals(1700.0, s.position(), 1.0)
    }

    /** While the data of the account is being deleted nothing starts, not even with the button on the headphones. */
    @Test
    fun nothingPlaysWhileSigningOut() {
        val s = loaded()
        lorecue.leaving = true
        browser.play()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
        assertTrue(!s.wantsToPlay)
        s.unload()
        browser.setMediaItem(MediaItem.Builder().setMediaId("one").build())
        browser.play()
        repeat(10) {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(null, s.book)
        lorecue.leaving = false
    }

    /** The play button starts the service in the foreground. If nothing plays after all, a notification still comes in time. */
    @Test
    fun aMediaButtonAlwaysShowsANotificationInTime() {
        lorecue.prefs.lastBookId = ""
        val s = service.get()
        s.onStartCommand(android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON), 0, 1)
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        assertEquals(null, nm.getNotificationChannel("start"))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3600))
        // Shown, and taken away again at once because nothing plays
        assertNotNull(nm.getNotificationChannel("start"))
        assertTrue(shadowOf(s).isForegroundStopped && shadowOf(s).isStoppedBySelf)
    }

    /** Somebody presses play again and again. The time Android gives still runs from the first press. */
    @Test
    fun pressingAgainDoesNotPutTheNotificationOff() {
        lorecue.prefs.lastBookId = ""
        val s = service.get()
        repeat(3) {
            s.onStartCommand(android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON), 0, 1)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1300))
        }
        assertNotNull(context.getSystemService(android.app.NotificationManager::class.java).getNotificationChannel("start"))
    }

    /** Skipping in the notification of a paused book uses the same command. It must not close the player. */
    @Test
    fun skippingWhilePausedKeepsThePlayer() {
        val s = loaded()
        fun press(key: Int) = s.onStartCommand(
            android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON).putExtra(android.content.Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key)), 0, 1,
        )
        press(android.view.KeyEvent.KEYCODE_MEDIA_REWIND)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(8))
        assertTrue(!shadowOf(s).isStoppedBySelf)
        assertEquals("one", s.book?.id)
    }

    /** The position of the loaded book could not be stored. Nothing says that it was. */
    @Test
    fun aMoveThatWasNotStoredIsNoSuccess(): Unit = ScreenRig(signedIn = false).use { rig ->
        val s = loaded()
        PlayerLink::class.java.getDeclaredField("controller").apply { isAccessible = true }.set(rig.shell.player, browser)
        // The rig starts the app anew, but shell and service have to share one recorder here
        io.github.gittezla.lorecue.ui.Shell::class.java.getDeclaredField("lorecue").apply { isAccessible = true }.set(rig.shell, lorecue)
        val db = lorecue.db.writableDatabase
        for (what in listOf("INSERT", "UPDATE")) db.execSQL("CREATE TRIGGER full_$what BEFORE $what ON progress BEGIN SELECT RAISE(ABORT, 'full'); END")
        assertTrue(!rig.shell.moveTo("one", 2500.0, Note.SEEK))
        assertEquals(1500.0, lorecue.db.progress("one")!!.time, 0.5)
        for (what in listOf("INSERT", "UPDATE")) db.execSQL("DROP TRIGGER full_$what")
        assertTrue(rig.shell.moveTo("one", 2600.0, Note.SEEK))
        assertEquals(2600.0, lorecue.db.progress("one")!!.time, 0.5)
        assertEquals("one", s.book?.id)
    }

    /** Play at the headset, and pause again before anything was heard. The book stays in the player. */
    @Test
    fun pausingWhileItStartsKeepsTheBook() {
        val s = loaded()
        fun flag(name: String) = field(name)
        // The plain notification is up already
        flag("placeholder").setBoolean(s, true)
        (flag("foreground").get(s) as Runnable).run()
        assertTrue(!shadowOf(s).isStoppedBySelf)
        assertEquals("one", s.book?.id)
        assertEquals(false, flag("placeholder").getBoolean(s))
        // The app is swiped away while something is starting. Android still waits for the notification then
        flag("foregroundDue").setBoolean(s, true)
        s.onTaskRemoved(null)
        assertTrue(!shadowOf(s).isStoppedBySelf)
        flag("foregroundDue").setBoolean(s, false)
        s.onTaskRemoved(null)
        assertTrue(shadowOf(s).isStoppedBySelf)
    }

    /** The book was taken away while it was playing. The empty player ends when the app is swiped away. */
    @Test
    fun anEmptyPlayerEndsWithTheApp() {
        val s = loaded()
        play(s)
        s.onTaskRemoved(null)
        assertTrue(!shadowOf(s).isStoppedBySelf)
        s.unload()
        s.onTaskRemoved(null)
        assertTrue(shadowOf(s).isStoppedBySelf)
    }
}
