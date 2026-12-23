package io.github.gittezla.lorecue.data

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.core.Backup
import io.github.gittezla.lorecue.core.BackupBook
import io.github.gittezla.lorecue.core.BackupRules
import io.github.gittezla.lorecue.core.ReadMark
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The format of a backup. Reading is lenient: unknown fields are ignored, a broken entry is missing, the rest
 * still counts.
 */
object BackupJson {
    const val FORMAT = 1

    fun format(b: Backup): JSONObject {
        val books = JSONObject()
        for (key in b.books.keys.sorted()) {
            val book = b.books.getValue(key)
            if (book.empty) continue
            val o = JSONObject()
            book.position?.let { o.put("position", mark(it)) }
            if (book.marks.isNotEmpty()) o.put("bookmarks", JSONArray().apply { book.marks.forEach { put(mark(it)) } })
            if (book.turns.isNotEmpty()) o.put("questions", BookChat.toJson(book.turns))
            books.put(key, o)
        }
        return JSONObject().put("format", FORMAT).put("books", books)
    }

    fun parse(o: JSONObject): Backup {
        val books = o.optJSONObject("books") ?: JSONObject()
        return Backup(
            books.keys().asSequence().filter { KEY.matches(it) }.mapNotNull { key ->
                books.optJSONObject(key)?.let { b ->
                    key to BackupBook(b.optJSONObject("position")?.let { mark(it) }, objects(b.optJSONArray("bookmarks")).mapNotNull { mark(it) }, BookChat.fromJson(b.optJSONArray("questions")))
                }
            }.filter { !it.second.empty }.toMap(),
        )
    }

    /** Checksum of a state: only a changed one goes to the server. */
    fun hash(o: JSONObject): String =
        MessageDigest.getInstance("SHA-256").digest(o.toString().toByteArray()).joinToString("") { "%02x".format(it) }

    private fun mark(m: ReadMark) = JSONObject().put("sentence", m.sentence).put("at", m.at)
        .apply { if (m.time >= 0) put("time", m.time); if (m.words.isNotEmpty()) put("words", m.words) }

    private fun mark(o: JSONObject): ReadMark? =
        o.optInt("sentence", -1).takeIf { it >= 0 }?.let { ReadMark(it, o.optLong("at"), o.optDouble("time", -1.0), o.optString("words")) }

    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    /** The key of a text. It becomes a file name too, so nothing else is accepted. */
    internal val KEY = Regex("[0-9A-Za-z_-]{1,80}")
}

/**
 * The backup of the user's own reading data on the Lorecue server: bookmarks, reading positions and questions. It
 * runs quietly and reports no errors; what did not arrive goes along next time.
 *
 * Before the first upload after signing in, the app checks whether the server holds a backup that is missing here.
 * If so, everything waits for the user's answer ([offer]).
 *
 * [fetch] returns the server's answer, null without a backup. Everything here blocks except [offer] and [savedAt].
 */
class ServerBackup(
    private val store: ReadStore,
    private val prefs: Prefs,
    private val fetch: () -> String?,
    private val send: (String) -> Unit,
    private val notify: (() -> Unit) -> Unit = { it() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Result {
        SAVED, UNCHANGED,

        /** There is nothing to back up yet. */
        EMPTY,

        /** The server holds a backup that is missing here. Nothing is uploaded until the user has answered. */
        OFFER,
        OFFLINE, TOO_LARGE, FAILED,
    }

    /** The backup the user has not decided about yet. */
    @Volatile
    var offer: Backup? = null
        private set

    /** When the last backup was made, 0 = never. */
    val savedAt: Long get() = prefs.backupAt

    /** The phone holds something that is not in the last backup. Signing out would delete it. */
    val unsaved: Boolean get() = store.backup().let { !it.empty && BackupJson.hash(BackupJson.format(it)) != prefs.backupHash }

    private var failedAt = 0L

    /** Called on the main thread when [offer] or [savedAt] changed. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    private fun changed() = notify { listeners.forEach { it() } }

    /** By itself, on the side: at most every [gapMs], after a failure two minutes later at the earliest. */
    @Synchronized
    fun auto(gapMs: Long = BackupRules.GAP_MS) {
        if (offer != null || !BackupRules.rested(prefs.backupAt, now(), gapMs) || !BackupRules.rested(failedAt, now(), RETRY_MS)) return
        run()
    }

    /** Backs up now. */
    @Synchronized
    fun run(): Result {
        val result = try {
            attempt()
        } catch (_: AuthException) {
            Result.OFFLINE
        } catch (_: ApiException) {
            Result.FAILED
        } catch (_: IOException) {
            Result.OFFLINE
        } catch (_: Exception) {
            Result.FAILED
        }
        failedAt = if (result in WAIT_AFTER) now() else 0
        return result
    }

    private fun attempt(): Result {
        val here = store.backup()
        val data = BackupJson.format(here)
        val hash = BackupJson.hash(data)
        return when (BackupRules.next(prefs.backupAnswered, here, hash != prefs.backupHash)) {
            BackupRules.Step.LOOK -> {
                if (offer == null) {
                    val saved = saved()
                    if (saved == null || !BackupRules.adds(here, saved)) {
                        prefs.backupAnswered = true
                        return attempt()
                    }
                    offer = saved
                    changed()
                }
                Result.OFFER
            }
            BackupRules.Step.NOTHING -> if (here.empty) Result.EMPTY else Result.UNCHANGED
            BackupRules.Step.SEND -> {
                val body = JSONObject().put("device", prefs.deviceId).put("data", data).toString()
                if (body.toByteArray().size > MAX_BYTES) return Result.TOO_LARGE
                send(body)
                prefs.backupHash = hash
                prefs.backupAt = now()
                changed()
                Result.SAVED
            }
        }
    }

    /** The latest version on the server, null without one. Failures come as exceptions. */
    fun saved(): Backup? = fetch()?.let { JSONObject(it).optJSONObject("data") }?.let { BackupJson.parse(it) }?.takeIf { !it.empty }

    /** Adds what the backup has more of. That also answers the offer. */
    @Synchronized
    fun restore(saved: Backup) {
        store.restore(saved)
        answered()
    }

    /** The user does not want the backup: from now on the state of this phone is backed up. */
    @Synchronized
    fun decline() = answered()

    private fun answered() {
        prefs.backupAnswered = true
        prefs.backupHash = ""
        offer = null
        changed()
    }

    /** After signing out, or with another server: whether there is a backup has to be checked again. */
    @Synchronized
    fun reset() {
        prefs.clearBackup()
        failedAt = 0
        offer = null
        changed()
    }

    private companion object {
        const val MAX_BYTES = 5_000_000
        const val RETRY_MS = 2 * 60_000L
        val WAIT_AFTER = setOf(Result.OFFLINE, Result.FAILED, Result.TOO_LARGE)
    }
}
