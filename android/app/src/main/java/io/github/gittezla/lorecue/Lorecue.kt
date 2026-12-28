package io.github.gittezla.lorecue

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import io.github.gittezla.lorecue.core.BackupRules
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.ListenStats
import io.github.gittezla.lorecue.core.ProgressState
import io.github.gittezla.lorecue.core.ReadEntry
import io.github.gittezla.lorecue.core.Recap
import io.github.gittezla.lorecue.core.Recorder
import io.github.gittezla.lorecue.core.SyncEngine
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.Db
import io.github.gittezla.lorecue.data.Prefs
import io.github.gittezla.lorecue.data.ReadStore
import io.github.gittezla.lorecue.data.ServerBackup
import io.github.gittezla.lorecue.data.TextLoader
import io.github.gittezla.lorecue.data.TokenVault
import io.github.gittezla.lorecue.download.Downloads
import io.github.gittezla.lorecue.net.AbsApi
import io.github.gittezla.lorecue.net.DeviceInfo
import io.github.gittezla.lorecue.net.Library
import io.github.gittezla.lorecue.net.LoreApi
import io.github.gittezla.lorecue.sync.SyncReason
import io.github.gittezla.lorecue.sync.SyncRunner
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** All parts of the app in one place. Screens, the playback service and background work get the same object from [get]. */
class Lorecue private constructor(val app: Context) {
    val prefs = Prefs(app)
    val db = Db(app)
    val io: ExecutorService = Executors.newFixedThreadPool(3) { r -> Thread(r, "lorecue-io") }
    val main = Handler(Looper.getMainLooper())

    /** Only for loading a book into the player, so that hanging requests in [io] do not hold it up. */
    val playIo: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "lorecue-load") }

    val api = AbsApi({ prefs.serverUrl }, TokenVault(app), ::deviceInfo, { prefs.loreUrl }) { db.book(it) }
    val lore = LoreApi({ prefs.loreUrl }, api)

    val read = ReadStore(app, { lore.books() }, { lore.book(it) }, { key, index -> lore.image(key, index) }, { lore.knowledge(it) }) {
        prefs.canAsk = it.ask
        prefs.summaryAccess = it.summaries
    }

    /** Fetches the texts of all books when the user asks for it. */
    val texts = TextLoader(read, { downloads.usable() }, { work -> Thread(work, "lorecue-texts").start() }, { main.post(it) })

    val chat = BookChat(read, { key, body -> lore.ask(key, body) }, { work -> Thread(work, "lorecue-ask").start() }, { main.post(it) })

    val backup = ServerBackup(read, prefs, { lore.backup() }, { lore.sendBackup(it) }, { main.post(it) }, sameAccount = { sameAccount })

    /** The data on the phone belongs to the account that is signed in. After another one signed in only once the old data is gone. */
    val sameAccount get() = prefs.userId.isEmpty() || api.userId.isEmpty() || prefs.userId == api.userId

    /** Whose data the app may fetch and store right now, null while nobody is signed in or the accounts are being switched. */
    val owner: Owner? get() = if (api.loggedIn && sameAccount) Owner(prefs.serverUrl, api.userId) else null

    /**
     * Somebody is signing out or switching accounts right now. Until that is over nothing starts to play. The player
     * would write into what is being deleted.
     */
    @Volatile
    var leaving = false

    /** Goes up with every account that leaves the phone. Together with [storing] it keeps late answers out of the next one. */
    @Volatile
    internal var round = 0
        private set
    private val storing = Any()

    /** Asks the server and stores the answer, unless the account has left the phone in the meantime. Blocks. */
    internal fun <T> fetchAndKeep(ask: () -> T, store: (T) -> Unit): T {
        val asked = round
        val answer = ask()
        synchronized(storing) {
            if (asked != round || !sameAccount) throw IOException("the account has changed")
            store(answer)
        }
        return answer
    }

    /** The book that is playing or about to play. Syncing does not touch its position. */
    @Volatile
    var playingItem: String? = null

    /** Called on the main thread when tracks and chapters of a book were fetched again because the server changed it. */
    val bookListeners = CopyOnWriteArrayList<(String) -> Unit>()

    val engine = SyncEngine(db, api, System::currentTimeMillis, { it == playingItem }, ::log) { id -> db.book(id)?.title ?: id }
    val recorder = Recorder(db, System::currentTimeMillis, SystemClock::elapsedRealtime, newId = { UUID.randomUUID().toString() })
    val sync = SyncRunner(app, db, api, engine, ::log, { sameAccount }) {
        refreshStats(STATS_MAX_AGE_MS)
        io.execute { if (canBackUp) backup.auto() }
    }
    val covers = Covers(this)
    val downloads = Downloads(this)

    /**
     * Somebody signed in before, even if the server no longer accepts it. Library, downloads and positions stay
     * usable then; only signing out removes the account.
     */
    val hasAccount get() = api.loggedIn || prefs.userId.isNotEmpty()

    /** A Lorecue server is set up: reading, reading along and book knowledge are available. */
    val hasLore get() = prefs.loreUrl.isNotEmpty()

    private val canBackUp get() = hasLore && api.loggedIn && sameAccount

    val version: String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"

    fun log(text: String) {
        runCatching { db.log(System.currentTimeMillis(), text) }
    }

    private fun deviceInfo() = DeviceInfo(prefs.deviceId, Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, version)

    /** The libraries as last seen, for the menu that switches between them. */
    @Volatile
    var libraries: List<Library> = emptyList()
        internal set

    /** Fetches the list of the library and stores it. Blocks. */
    fun refreshLibrary(): List<Book> {
        var libraryId = ""
        fetchAndKeep({ api.libraries() }) { all ->
            libraries = all
            libraryId = prefs.libraryId
            if (all.none { it.id == libraryId }) {
                libraryId = all.firstOrNull()?.id.orEmpty()
                if (libraryId.isNotEmpty()) prefs.libraryId = libraryId
            }
        }
        if (libraryId.isEmpty()) return emptyList()
        fetchAndKeep({ api.items(libraryId) }) { books ->
            db.saveLibrary(libraryId, books)
            prefs.libraryLoadedAt = System.currentTimeMillis()
        }
        // Fetch books the server changed (file replaced, new chapters) while it can be reached. The book that is
        // playing waits until next time, so that no file disappears under the playback
        for (id in db.staleBooks(libraryId)) {
            if (id == playingItem) continue
            if (runCatching { refreshBook(id) }.isSuccess) main.post { bookListeners.forEach { it(id) } }
        }
        refreshTexts()
        return db.books(libraryId)
    }

    /** Fetches the list of texts, and the text of the last book so that it is there on the go. Blocks. */
    fun refreshTexts(maxAgeMs: Long = TEXTS_MAX_AGE_MS) {
        if (!api.loggedIn || !sameAccount || !hasLore) return
        read.refreshList(maxAgeMs)
        read.entryForItem(prefs.lastBookId)?.let { read.prefetch(it.key) }
        // The knowledge is small, so take it along for all texts on the phone
        read.refreshLore()
    }

    /**
     * Fetches the server's listening statistics if they are older than [maxAgeMs]. Blocks. Returns true if there are
     * new numbers. Without a connection the last state and what the phone counted itself still count.
     */
    fun refreshStats(maxAgeMs: Long): Boolean {
        if (!api.loggedIn || System.currentTimeMillis() - prefs.statsLoadedAt < maxAgeMs) return false
        return runCatching {
            fetchAndKeep({ api.listeningDays() }) {
                db.saveServerDays(it)
                prefs.statsLoadedAt = System.currentTimeMillis()
            }
            true
        }.getOrDefault(false)
    }

    /** Backs up after reading without waiting for the next sync. */
    fun backupSoon() {
        if (canBackUp) io.execute { backup.auto(BackupRules.LEAVE_GAP_MS) }
    }

    /**
     * Should the app offer "Where was I?" for this text? Only if the text is on the phone, started but not finished,
     * and was neither heard nor read for [Recap.PAUSE_MS].
     */
    fun recapDue(entry: ReadEntry): Boolean {
        if (!read.cached(entry.key)) return false
        val heard = db.progress(entry.itemId)
        val mark = read.position(entry.key)
        if (ProgressState.finished(db.book(entry.itemId), heard)) return false
        if ((heard?.time ?: 0.0) <= RECAP_FROM_S && (mark?.sentence ?: 0) <= 0) return false
        return Recap.due(maxOf(heard?.updatedAt ?: 0, mark?.at ?: 0), read.recapClosedAt(entry.key), System.currentTimeMillis())
    }

    /** Listening time per day from the phone's own count and the server's statistics. */
    fun stats(): ListenStats = ListenStats.combine(db.heardDays(), db.serverDays())

    /** Fetches tracks and chapters of a book and stores them. Blocks. */
    fun refreshBook(itemId: String): Book {
        val book = fetchAndKeep({ api.item(itemId) }) { db.saveBook(it) }
        downloads.dropForeign(book)
        return book
    }

    /** Uses another Lorecue server, or none if [address] is empty. Blocks. */
    fun setLoreServer(address: String) {
        if (address == prefs.loreUrl) return
        chat.reset(keepAnswers = true)
        texts.stop()
        // First the address, then the texts. What the old server still sends then finds that its time is over
        backup.reset { prefs.loreUrl = address }
        read.clearTexts()
        prefs.canAsk = false
        prefs.summaryAccess = SummaryAccess.NONE
        if (address.isNotEmpty()) refreshTexts(0)
    }

    /** What signing out would lose: listening positions the server does not have yet, and reading data without a backup. */
    data class Loss(val positions: Int, val reading: Boolean) {
        val none get() = positions == 0 && !reading
    }

    /** Counts afresh. The state of the sync can be a minute old. Blocks. */
    fun wouldLose() = Loss(sync.openItems(), !chat.flush() || backup.unsaved)

    /**
     * One last sync and backup before signing out, because [signOut] deletes everything on this phone. Returns what is
     * still only here, so ask first. Blocks for half a minute at most, plus the backup.
     */
    fun secure(): Loss {
        runCatching { sync.runAndWait(SyncReason.SIGN_OUT, 30) }
        chat.flush()
        if (canBackUp) backup.secure()
        return wouldLose()
    }

    /** Signs out: deletes the tokens and everything that belongs to the account. [secure] comes first. Blocks. */
    @Synchronized
    fun signOut() {
        leaving = true
        try {
            downloads.stopAll()
            api.logout()
            wipeAccount()
            // The tokens once more, in case the storage was full before everything else was deleted
            api.forget()
        } finally {
            leaving = false
            sync.accountChanged()
        }
    }

    /**
     * Another account signed in than the one whose data is on the phone: deletes that data and takes the new account
     * over. If two screens ask for it, the second one waits and finds nothing left to delete. Blocks.
     */
    @Synchronized
    fun switchAccount() {
        leaving = true
        try {
            // Signed out in the meantime, so there is no account that could take over
            check(api.loggedIn) { "Nobody is signed in" }
            if (!sameAccount) wipeAccount()
            welcome()
        } finally {
            leaving = false
            sync.accountChanged()
        }
    }

    /** Takes over the account that signed in. Blocks. */
    fun welcome() {
        prefs.userId = api.userId
        log("Signed in")
        runCatching { refreshLibrary() }
    }

    /** Deletes everything that belongs to the previous account. The addresses stay for the next sign-in. Blocks. */
    fun wipeAccount() {
        // Waits for a backup that is running, it would find half of the data otherwise
        backup.reset()
        chat.reset()
        texts.stop()
        downloads.deleteAll()
        api.cancel()
        lore.cancel()
        sync.alone {
            synchronized(storing) {
                round++
                recorder.forget()
                db.wipe()
                engine.reset()
                covers.clear()
                libraries = emptyList()
            }
        }
        read.clear()
        prefs.clearAccount()
    }

    companion object {
        /** The server works out the statistics from all sessions, so it is not asked more often than this. */
        const val STATS_MAX_AGE_MS = 30 * 60_000L

        /** Whoever has barely started an audiobook needs no "Where was I?". */
        private const val RECAP_FROM_S = 60.0

        /** The list of texts is fetched at most this often. */
        const val TEXTS_MAX_AGE_MS = 10 * 60_000L

        // Only holds the application context, which lives as long as the process anyway
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: Lorecue? = null

        fun get(context: Context): Lorecue =
            instance ?: synchronized(this) {
                instance ?: Lorecue(context.applicationContext).also {
                    instance = it
                    // The app was ended between signing in and noting whose data this is
                    if (it.prefs.userId.isEmpty() && it.api.loggedIn) it.prefs.userId = it.api.userId
                    it.sync.start()
                }
            }
    }
}

/** An account on a server. */
data class Owner(val server: String, val user: String)

/** Covers: fetched from the server once, then a file on the phone, also for the notification. */
class Covers(private val lorecue: Lorecue) {
    private val dir = File(lorecue.app.filesDir, "covers").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val missing = HashSet<String>()

    /** Counts up when everything is deleted. What was on its way then belongs to the old account. Guarded by [missing]. */
    private var generation = 0

    private fun now() = synchronized(missing) { generation }

    fun file(itemId: String) = File(dir, "$itemId.jpg")

    /** The cover if it is in memory already. */
    fun ready(itemId: String): Bitmap? = memory.get(itemId)

    /** Delivers the cover once it is there. [done] runs on the main thread, with null if there is none. */
    fun load(itemId: String, done: (Bitmap?) -> Unit) {
        memory.get(itemId)?.let { done(it); return }
        val asked = now()
        lorecue.io.execute {
            val bitmap = runCatching { decode(itemId) ?: fetch(itemId) }.getOrNull()
            synchronized(missing) { if (bitmap != null && asked == generation) memory.put(itemId, bitmap) }
            lorecue.main.post { done(bitmap) }
        }
    }

    private fun decode(itemId: String): Bitmap? = file(itemId).takeIf { it.length() > 0 }?.let { BitmapFactory.decodeFile(it.path) }

    /** Fetches from the server. Blocks; a missing cover is not looked for again until the next start. */
    fun fetch(itemId: String): Bitmap? {
        synchronized(missing) { if (itemId in missing) return null }
        if (!lorecue.api.loggedIn) return null
        // A temporary file for each request: app and car can fetch the same cover at the same time
        val tmp = File(dir, "$itemId.${System.nanoTime()}.tmp")
        try {
            lorecue.fetchAndKeep({ download(itemId, tmp) }) { there -> if (there) tmp.renameTo(file(itemId)) }
        } finally {
            tmp.delete()
        }
        return decode(itemId)
    }

    private fun download(itemId: String, to: File): Boolean {
        val asked = now()
        return lorecue.api.http.newCall(Request.Builder().url(lorecue.api.coverUrl(itemId)).build()).execute().use { response ->
            if (response.code == 404) synchronized(missing) { if (asked == generation) missing += itemId }
            if (response.isSuccessful) to.outputStream().use { out -> response.body.byteStream().copyTo(out) }
            response.isSuccessful
        }
    }

    fun clear() {
        synchronized(missing) {
            generation++
            missing.clear()
            memory.evictAll()
        }
        dir.listFiles()?.forEach { it.delete() }
    }
}
