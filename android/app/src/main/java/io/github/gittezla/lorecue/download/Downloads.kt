package io.github.gittezla.lorecue.download

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteException
import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Track
import io.github.gittezla.lorecue.Owner
import io.github.gittezla.lorecue.data.FileRow
import io.github.gittezla.lorecue.data.FileVersion
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Audiobooks for listening offline. The files are in the private storage of the app.
 *
 * Every download belongs to the account and server it was started with. Before anything is deleted the running work is
 * stopped and waited for, and whatever it stores goes through [Job.keep], which refuses once the account has changed.
 */
class Downloads(private val lorecue: Lorecue) {
    enum class State { NONE, PARTIAL, RUNNING, DONE }

    data class Info(val state: State, val done: Long, val total: Long) {
        val percent get() = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
    }

    private val dir = File(lorecue.app.filesDir, "audio")
    internal val running: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()

    /** One run of a [DownloadWorker]. */
    internal inner class Job(val itemId: String, val owner: Owner) {
        @Volatile
        private var stopped = false

        @Volatile
        private var call: Call? = null
        internal val ended = CountDownLatch(1)

        /** Somebody ended it on purpose. */
        val cancelled get() = stopped

        /** Stops the work wherever it is. A request that waits for data ends at once. */
        fun stop() {
            stopped = true
            call?.cancel()
        }

        fun execute(call: Call): Response {
            this.call = call
            if (stopped) call.cancel()
            return call.execute()
        }

        fun check() {
            if (stopped || lorecue.owner != owner) throw Stopped()
        }

        /** Runs [store] if the download still counts. Nobody deletes files or rows in the meantime. */
        fun <T> keep(store: () -> T): T = synchronized(gate) {
            check()
            store()
        }
    }

    /** The download was cancelled, or the account it belongs to is no longer signed in. */
    internal class Stopped : IOException("stopped")

    private val gate = Any()
    private val jobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /** null if the account [owner] is not the one that is signed in. */
    internal fun begin(itemId: String, owner: Owner): Job? = synchronized(gate) {
        if (lorecue.owner == owner) Job(itemId, owner).also { jobs += it } else null
    }

    internal fun end(job: Job) {
        jobs -= job
        job.ended.countDown()
    }

    /** Stops the running work and waits until it has ended. After that none of it stores anything any more. */
    private fun stop(which: (Job) -> Boolean) {
        val ending = synchronized(gate) { jobs.filter(which).onEach { it.stop() } }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(STOP_S)
        for (job in ending) job.ended.await(until - System.nanoTime(), TimeUnit.NANOSECONDS)
    }

    /** Why the download of a book last stopped, if the user has to do something about it. */
    private val problems = ConcurrentHashMap<String, String>()

    fun problem(itemId: String): String? = problems[itemId]

    internal fun failed(itemId: String, message: String) {
        problems[itemId] = message
        lorecue.log("Download stopped. $message")
    }

    /** It goes on by itself, but the user should know why nothing moves. */
    internal fun waiting(itemId: String, message: String) {
        problems[itemId] = message
    }

    internal fun succeeded(itemId: String) {
        problems -= itemId
    }

    /** Free space where the books are. Android clears nothing for the app, so only what is really free counts. */
    @SuppressLint("UsableSpace")
    internal var usable: () -> Long = { lorecue.app.filesDir.usableSpace }

    /** Books that are being deleted right now, and those that are to be downloaded again right after that. */
    private val deleting: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val again = ConcurrentHashMap<String, Book>()

    fun addListener(l: (String) -> Unit) = listeners.add(l)
    fun removeListener(l: (String) -> Unit) = listeners.remove(l)
    internal fun changed(itemId: String) = lorecue.main.post { listeners.forEach { it(itemId) } }

    internal fun target(itemId: String, track: Track) = File(File(dir, itemId), "%03d_%s%s".format(track.index, track.ino, track.ext))

    fun info(book: Book): Info {
        // Only what is really there. A row alone does not make a book that plays on the go
        val inos = book.tracks.mapTo(HashSet()) { it.ino }
        val rows = lorecue.db.files(book.id).filter { (inos.isEmpty() || it.ino in inos) && it.present() }
        val total = book.tracks.sumOf { it.size }.takeIf { it > 0 } ?: rows.sumOf { it.size }
        val done = rows.sumOf { it.done }
        val state = when {
            book.tracks.isNotEmpty() && rows.count { it.complete } == book.tracks.size -> State.DONE
            book.id in running -> State.RUNNING
            rows.isNotEmpty() -> State.PARTIAL
            else -> State.NONE
        }
        return Info(state, done, total)
    }

    /** Books that are on the phone completely. */
    fun completeIds(): Set<String> = lorecue.db.allFiles().mapTo(HashSet()) { it.itemId }
        .filterTo(HashSet()) { id -> lorecue.db.book(id)?.let { info(it).state == State.DONE } == true }

    /** The complete file of a track, or null. */
    fun localFile(itemId: String, ino: String): File? =
        lorecue.db.files(itemId).firstOrNull { it.ino == ino && it.complete && it.present() }?.let { File(it.path) }

    fun start(book: Book) {
        val owner = lorecue.owner ?: return failed(book.id, lorecue.app.getString(R.string.download_sign_in))
        problems -= book.id
        if (book.id in deleting) {
            again[book.id] = book
            // Perhaps the deleting has just ended
            if (book.id in deleting) return
            again -= book.id
        }
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(Data.Builder().putString("itemId", book.id).putString("server", owner.server).putString("user", owner.user).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_S, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        // Work that waits for another try after failures gives way to the new one
        val policy = if (book.id in running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
        WorkManager.getInstance(lorecue.app).enqueueUniqueWork(workName(book.id), policy, request)
        running += book.id
        changed(book.id)
    }

    /**
     * Deletes files that no longer belong to the tracks of the book. The server replaced the file, and the old one
     * would count as downloaded but never play. Another size means the same: when embedding metadata the server
     * writes new content into the old file.
     *
     * While the book is being downloaded only the worker itself cleans up ([byWorker]), or a file would disappear
     * under its hands.
     */
    internal fun dropForeign(book: Book, byWorker: Boolean = false) {
        if (!book.hasDetail) return
        val sizes = book.tracks.associate { it.ino to it.size }
        val dropped = synchronized(gate) {
            if (!byWorker && jobs.any { it.itemId == book.id }) return
            val foreign = lorecue.db.files(book.id).filter { row -> sizes[row.ino].let { it == null || replaced(row, it) } }
            foreign.forEach {
                File(it.path).delete()
                lorecue.db.deleteFile(book.id, it.ino)
            }
            foreign.isNotEmpty()
        }
        if (dropped) changed(book.id)
    }

    /** Cancels the download and deletes everything downloaded for this book. */
    fun delete(itemId: String) {
        deleting += itemId
        again -= itemId
        val cancelled = WorkManager.getInstance(lorecue.app).cancelUniqueWork(workName(itemId))
        running -= itemId
        problems -= itemId
        lorecue.io.execute {
            try {
                runCatching { cancelled.result.get(5, TimeUnit.SECONDS) }
                stop { it.itemId == itemId }
                synchronized(gate) {
                    // The files first. With a full storage the database could not be written before
                    File(dir, itemId).deleteRecursively()
                    lorecue.db.deleteFiles(itemId)
                }
            } catch (e: SQLiteException) {
                // Rows without a file do not count anyway
                lorecue.log("The list of downloads could not be updated (${e.javaClass.simpleName})")
            } finally {
                deleting -= itemId
                changed(itemId)
                again.remove(itemId)?.let { book -> lorecue.main.post { start(book) } }
            }
        }
    }

    /** Cancels every download and waits for the end of the running one. Blocks. */
    fun stopAll() {
        again.clear()
        runCatching { WorkManager.getInstance(lorecue.app).cancelAllWorkByTag(TAG).result.get(5, TimeUnit.SECONDS) }
        stop { true }
        running.clear()
        problems.clear()
    }

    /** Stops everything and deletes all files. Blocks. */
    fun deleteAll() {
        stopAll()
        synchronized(gate) {
            dir.deleteRecursively()
            lorecue.db.deleteAllFiles()
        }
    }

    fun usedBytes(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun workName(itemId: String) = "download-$itemId"

    companion object {
        const val TAG = "download"
        private const val RETRY_S = 30L

        /** A cover is the only request that cannot be cancelled, and it ends by itself before this. */
        private const val STOP_S = 25L
    }
}

/**
 * Downloads the files of a book one after the other. After an interruption it goes on where it stopped, but only if the
 * server still has the same version of the file. Otherwise that file starts again from the beginning.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    @Volatile
    private var job: Downloads.Job? = null

    override fun doWork(): Result {
        val lorecue = Lorecue.get(applicationContext)
        val itemId = inputData.getString("itemId") ?: return Result.failure()
        val downloads = lorecue.downloads
        val owner = Owner(inputData.getString("server").orEmpty(), inputData.getString("user").orEmpty())
        val job = downloads.begin(itemId, owner)
        this.job = job
        if (isStopped) job?.stop()
        if (job == null) {
            lorecue.log("A download was dropped because its account is not signed in")
            downloads.running -= itemId
            downloads.changed(itemId)
            return Result.failure()
        }
        downloads.running += itemId
        try {
            val book = lorecue.db.book(itemId)?.takeIf { it.hasDetail } ?: refresh(lorecue, job)
            job.check()
            runCatching { lorecue.covers.fetch(itemId) }
            runCatching { setForegroundAsync(foreground(book.title, 0)).get() }
            try {
                load(lorecue, job, book)
            } catch (e: ChangedException) {
                // The list of tracks is out of date, so fetch it once. If it does not fit then either, trying again never helps
                lorecue.log("Download of ${book.title}, ${e.message}")
                load(lorecue, job, refresh(lorecue, job))
            }
            downloads.succeeded(itemId)
            lorecue.log("Downloaded ${book.title}")
            return Result.success()
        } catch (_: Downloads.Stopped) {
            // Nobody cancelled it, but another request found out that the sign-in has expired
            return if (!job.cancelled && !lorecue.api.loggedIn) failed(R.string.download_sign_in) else Result.failure()
        } catch (e: ChangedException) {
            return failed(if (e.missing) R.string.download_missing else R.string.download_mismatch)
        } catch (_: NoSpace) {
            return failed(R.string.download_no_space)
        } catch (_: AuthException) {
            return failed(R.string.download_sign_in)
        } catch (e: ApiException) {
            // The server is overloaded or restarting: go on later by itself, as without a connection
            if (retryLater(e.code) && !isStopped) {
                if (runAttemptCount >= QUIET_TRIES) downloads.waiting(itemId, applicationContext.getString(R.string.download_waiting, e.code))
                return Result.retry()
            }
            return failed(R.string.download_refused, e.code)
        } catch (_: IOException) {
            // The network is gone. WorkManager tries again after a while
            return if (isStopped) Result.failure() else Result.retry()
        } catch (_: SQLiteException) {
            // Not even the database has room any more
            return failed(R.string.download_no_space)
        } catch (e: Exception) {
            // For example a web page of a proxy in place of the details of the book
            lorecue.log("The download failed (${e.javaClass.simpleName})")
            return failed(R.string.download_failed)
        } finally {
            runCatching { lorecue.db.book(itemId)?.let { job.keep { downloads.dropForeign(it, byWorker = true) } } }
            downloads.running -= itemId
            downloads.end(job)
            downloads.changed(itemId)
        }
    }

    /** Ends the work with a message at the book. Nobody needs one after cancelling it. */
    private fun failed(message: Int, vararg args: Any): Result {
        val lorecue = Lorecue.get(applicationContext)
        if (!isStopped) lorecue.downloads.failed(inputData.getString("itemId").orEmpty(), applicationContext.getString(message, *args))
        return Result.failure()
    }

    /** WorkManager calls this when somebody cancels the work or the network is gone. */
    override fun onStopped() {
        job?.stop()
    }

    private fun refresh(lorecue: Lorecue, job: Downloads.Job): Book {
        job.check()
        val book = lorecue.api.item(job.itemId)
        job.keep { lorecue.db.saveBook(book) }
        job.keep { lorecue.downloads.dropForeign(book, byWorker = true) }
        return book
    }

    private fun load(lorecue: Lorecue, job: Downloads.Job, book: Book) {
        val downloads = lorecue.downloads
        val have = lorecue.db.files(book.id).filter { row -> row.present() && book.tracks.any { it.ino == row.ino && !replaced(row, it.size) } }.sumOf { it.done }
        if (!enoughSpace(book.tracks.sumOf { it.size } - have, downloads.usable())) throw NoSpace()
        val total = book.tracks.sumOf { it.size }.coerceAtLeast(1)
        var before = 0L
        for (track in book.tracks) {
            fetch(lorecue, job, book, track) { doneInTrack ->
                val percent = ((before + doneInTrack) * 100 / total).toInt().coerceIn(0, 100)
                runCatching { setForegroundAsync(foreground(book.title, percent)) }
                downloads.changed(book.id)
            }
            before += track.size
        }
    }

    private fun fetch(lorecue: Lorecue, job: Downloads.Job, book: Book, track: Track, progress: (Long) -> Unit) {
        val file = lorecue.downloads.target(book.id, track)
        val row = lorecue.db.files(book.id).firstOrNull { it.ino == track.ino }
        if (row?.complete == true && row.present() && !replaced(row, track.size)) return
        // What the file holds beyond the last row may not have reached the storage before a crash
        var have = if (row != null && !row.complete) minOf(file.length(), row.done) else 0L
        // Without a known version nobody can tell whether the beginning fits the rest
        if (row == null || condition(row.version) == null || replaced(row, track.size) || (track.size > 0 && have > track.size)) have = 0
        try {
            if (have > 0 && resume(lorecue, job, book, track, file, row!!, have, progress)) return
            get(lorecue, job, book, track, null).use { response ->
                if (response.code != 200) throw IOException("status ${response.code} for a whole file")
                store(lorecue, job, book, track, file, response, 0, response.body.contentLength(), progress)
            }
        } catch (e: ChangedException) {
            // If the server just has no such file right now, it goes on later where it stopped
            if (!e.missing) discard(lorecue, job, book, track, file)
            throw e
        } catch (e: IOException) {
            if (generateSequence<Throwable>(e) { it.cause }.none { (it as? ErrnoException)?.errno == OsConstants.ENOSPC }) throw e
            // The unfinished rest makes room, so that the app can at least store the position again
            discard(lorecue, job, book, track, file)
            throw NoSpace()
        } catch (e: NoSpace) {
            discard(lorecue, job, book, track, file)
            throw e
        } catch (e: SQLiteException) {
            discard(lorecue, job, book, track, file)
            throw e
        }
    }

    /** Deletes an unfinished file, unless it belongs to somebody else by now. */
    private fun discard(lorecue: Lorecue, job: Downloads.Job, book: Book, track: Track, file: File) {
        runCatching {
            job.keep {
                file.delete()
                lorecue.db.deleteFile(book.id, track.ino)
            }
        }
    }

    /** Fetches the rest behind [have] bytes. false if the server has another version, so the beginning is of no use. */
    private fun resume(lorecue: Lorecue, job: Downloads.Job, book: Book, track: Track, file: File, row: FileRow, have: Long, progress: (Long) -> Unit): Boolean {
        // The last byte again if all are there. The answer then still tells the version and the length
        val from = if (track.size > 0) minOf(have, track.size - 1) else have
        return get(lorecue, job, book, track, from to checkNotNull(condition(row.version))).use { response ->
            val range = contentRange(response.header("Content-Range"))
            when {
                // It sends the whole file: another version, or a server that cannot resume
                response.code == 200 -> store(lorecue, job, book, track, file, response, 0, response.body.contentLength(), progress)
                response.code != 206 || range == null || range.first != from || range.second != row.size || !sameVersion(row.version, version(response)) -> return false
                else -> store(lorecue, job, book, track, file, response, from, range.second, progress)
            }
            true
        }
    }

    /** Asks for a file, or with [rest] for what follows a position as long as the version is still that one. */
    private fun get(lorecue: Lorecue, job: Downloads.Job, book: Book, track: Track, rest: Pair<Long, String>?): Response {
        job.check()
        // The server the download was started with. Without the encoding, OkHttp would unpack and hide the length
        val builder = Request.Builder().url(lorecue.api.fileUrl(book.id, track.ino, job.owner.server)).header("Accept-Encoding", "identity")
        if (rest != null) builder.header("Range", "bytes=${rest.first}-").header("If-Range", rest.second)
        val response = job.execute(lorecue.api.media.newCall(builder.build()))
        if (response.isSuccessful || (rest != null && response.code == 416)) return response
        response.close()
        if (response.code == 401) throw AuthException("The sign-in has expired")
        if (response.code == 404) throw ChangedException("the server has no file ${track.index + 1}", missing = true)
        throw ApiException(response.code, "status ${response.code} for file ${track.index + 1}")
    }

    /** Writes the body behind the first [from] bytes. [length] is the size of the whole file, negative if unknown. */
    private fun store(lorecue: Lorecue, job: Downloads.Job, book: Book, track: Track, file: File, response: Response, from: Long, length: Long, progress: (Long) -> Unit) {
        if (track.size > 0 && length >= 0 && length != track.size) throw ChangedException("file ${track.index + 1} has $length bytes instead of ${track.size}")
        val expected = if (track.size > 0) track.size else length.coerceAtLeast(0)
        val version = version(response)
        fun row(done: Long, complete: Boolean) = FileRow(book.id, track.ino, track.index, if (complete) done else expected, done, complete, file.path, version)
        val out = job.keep {
            file.parentFile?.mkdirs()
            // Shorten the file before noting the new version, or an old beginning could count as part of it
            RandomAccessFile(file, "rw").apply {
                setLength(from)
                seek(from)
                lorecue.db.saveFile(row(from, false))
            }
        }
        var have = from
        out.use {
            val buffer = ByteArray(256 * 1024)
            var lastNote = 0L
            response.body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (isStopped) throw Downloads.Stopped()
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    have += n
                    val now = SystemClock.elapsedRealtime()
                    if (lastNote == 0L || now - lastNote > 1000) {
                        lastNote = now
                        // Other apps may be filling the storage at the same time
                        if (lorecue.downloads.usable() < SPACE_RESERVE / 2) throw NoSpace()
                        // The row says how far the file is good. That has to be true after a power cut too
                        out.fd.sync()
                        job.keep { lorecue.db.saveFile(row(have, false)) }
                        progress(have)
                    }
                }
            }
            out.fd.sync()
        }
        if (expected > 0 && have != expected) {
            // Without a length in the answer this was the whole file, and it is another one than expected
            if (length < 0) throw ChangedException("file ${track.index + 1} has $have bytes instead of $expected")
            throw IOException("incomplete file ($have of $expected bytes)")
        }
        job.keep {
            if (file.length() != have) throw IOException("the file did not reach the storage")
            lorecue.db.saveFile(row(have, true))
        }
        progress(have)
    }

    private fun foreground(title: String, percent: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, applicationContext.getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(applicationContext.getString(R.string.download_running))
            .setContentText(title)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo(id.hashCode(), n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(id.hashCode(), n)
    }

    private companion object {
        const val CHANNEL = "downloads"

        /** A short outage needs no message. */
        const val QUIET_TRIES = 2
    }
}

/** The file on the server is not the one from the list of tracks, or the server does not have it ([missing]). */
private class ChangedException(message: String, val missing: Boolean = false) : Exception(message)

private class NoSpace : Exception()

private fun version(response: Response) = FileVersion(response.header("ETag").orEmpty(), response.header("Last-Modified").orEmpty())

/** What goes into If-Range. A weak ETag is not allowed there, so the date takes its place. null if there is neither. */
internal fun condition(v: FileVersion): String? = v.etag.takeIf { it.startsWith("\"") } ?: v.modified.ifEmpty { null }

/** Does the answer belong to the version the beginning came from? Whatever both of them say has to be equal. */
internal fun sameVersion(old: FileVersion, new: FileVersion): Boolean =
    (old.etag.isEmpty() || new.etag.isEmpty() || old.etag == new.etag) && (old.modified.isEmpty() || new.modified.isEmpty() || old.modified == new.modified)

/** First byte and full length from a header such as "bytes 100-199/200", null if one of them is missing. */
internal fun contentRange(header: String?): Pair<Long, Long>? =
    header?.let { Regex("""bytes (\d+)-\d+/(\d+)""").matchEntire(it.trim()) }?.let { m -> (m.groupValues[1].toLongOrNull() ?: return null) to (m.groupValues[2].toLongOrNull() ?: return null) }

/** Is another try worth it? Yes for server errors and "too many requests", not for a clear no such as 404. */
internal fun retryLater(code: Int): Boolean = code == 429 || code in 500..599

/** Does [needed] still fit? Some space stays free, otherwise the app could not store the position any more. */
internal fun enoughSpace(needed: Long, usable: Long): Boolean = needed <= 0 || usable - needed >= SPACE_RESERVE

private const val SPACE_RESERVE = 500L * 1024 * 1024

/** Is the file of this row really on the phone, as long as noted? An unfinished one may be longer. */
internal fun FileRow.present(): Boolean = File(path).length().let { it > 0 && if (complete) it == done else it >= done }

/** Does the downloaded file belong to another version? [size] is what the server says, 0 if it does not say. */
internal fun replaced(row: FileRow, size: Long): Boolean = size > 0 && row.size > 0 && row.size != size
