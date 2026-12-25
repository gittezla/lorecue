package io.github.gittezla.lorecue.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.Conflict
import io.github.gittezla.lorecue.core.HistoryEntry
import io.github.gittezla.lorecue.core.ListenSession
import io.github.gittezla.lorecue.core.LocalProgress
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ProgressState
import io.github.gittezla.lorecue.core.ProgressStore
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.core.Track
import org.json.JSONArray
import org.json.JSONObject

/** Which version of a file the server sent, by the headers ETag and Last-Modified. Empty where it did not say. */
data class FileVersion(val etag: String = "", val modified: String = "")

/** An audio file that is downloaded or downloading. */
data class FileRow(
    val itemId: String,
    val ino: String,
    val index: Int,
    val size: Long,
    val done: Long,
    val complete: Boolean,
    val path: String,
    val version: FileVersion = FileVersion(),
)

data class LogLine(val at: Long, val text: String)

/**
 * Everything the app keeps on the phone: books (a copy of the library), positions, listening sessions, history,
 * downloads and a short log. Every write is its own transaction and on disk at once (WAL), so nothing heard is
 * lost after a crash.
 */
class Db(context: Context, name: String? = "lorecue.db") : SQLiteOpenHelper(context, name, null, 2), ProgressStore {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE books(id TEXT PRIMARY KEY, libraryId TEXT NOT NULL, title TEXT NOT NULL, author TEXT NOT NULL, " +
                "narrator TEXT NOT NULL, series TEXT NOT NULL, duration REAL NOT NULL, addedAt INTEGER NOT NULL, " +
                "tracks TEXT, chapters TEXT, present INTEGER NOT NULL DEFAULT 1, changedAt INTEGER NOT NULL DEFAULT 0, detailAt INTEGER NOT NULL DEFAULT 0, ebook INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL(
            "CREATE TABLE progress(itemId TEXT PRIMARY KEY, time REAL NOT NULL, duration REAL NOT NULL, updatedAt INTEGER NOT NULL, " +
                "dirty INTEGER NOT NULL, version INTEGER NOT NULL, baseTime REAL, baseLastUpdate INTEGER, finished INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE sessions(id TEXT PRIMARY KEY, itemId TEXT NOT NULL, startedAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, " +
                "listened REAL NOT NULL, startTime REAL NOT NULL, time REAL NOT NULL, closed INTEGER NOT NULL, sentUpdatedAt INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL(
            "CREATE TABLE history(id INTEGER PRIMARY KEY AUTOINCREMENT, itemId TEXT NOT NULL, at INTEGER NOT NULL, time REAL NOT NULL, " +
                "fromTime REAL, note TEXT NOT NULL)",
        )
        db.execSQL("CREATE INDEX history_item ON history(itemId, id)")
        db.execSQL(
            "CREATE TABLE files(itemId TEXT NOT NULL, ino TEXT NOT NULL, idx INTEGER NOT NULL, size INTEGER NOT NULL, done INTEGER NOT NULL, " +
                "complete INTEGER NOT NULL, path TEXT NOT NULL, etag TEXT NOT NULL DEFAULT '', modified TEXT NOT NULL DEFAULT '', PRIMARY KEY(itemId, ino))",
        )
        db.execSQL("CREATE TABLE log(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, text TEXT NOT NULL)")
        // Listening time per day: what this phone counted (heard) and the server's statistics as last fetched (server_days)
        db.execSQL("CREATE TABLE heard(day TEXT PRIMARY KEY, seconds REAL NOT NULL)")
        db.execSQL("CREATE TABLE server_days(day TEXT PRIMARY KEY, seconds REAL NOT NULL)")
        createSyncTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createSyncTables(db)
            for (column in listOf("etag", "modified")) db.execSQL("ALTER TABLE files ADD COLUMN $column TEXT NOT NULL DEFAULT ''")
        }
    }

    /** What a sync has to know after the app was restarted: open questions, and positions the server never confirmed. */
    private fun createSyncTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE conflicts(itemId TEXT PRIMARY KEY, phoneTime REAL NOT NULL, time REAL NOT NULL, duration REAL NOT NULL, " +
                "lastUpdate INTEGER NOT NULL, finished INTEGER NOT NULL)",
        )
        db.execSQL("CREATE TABLE sent(itemId TEXT NOT NULL, time REAL NOT NULL, PRIMARY KEY(itemId, time))")
    }

    // ---- Positions (ProgressStore) ----

    override fun progress(itemId: String): LocalProgress? =
        readableDatabase.rawQuery("SELECT $PROGRESS_COLS FROM progress WHERE itemId=?", arrayOf(itemId)).use {
            if (it.moveToFirst()) it.toProgress() else null
        }

    override fun allProgress(): List<LocalProgress> =
        readableDatabase.rawQuery("SELECT $PROGRESS_COLS FROM progress", null).use { c -> c.map { it.toProgress() } }

    override fun record(itemId: String, time: Double, duration: Double, at: Long, session: ListenSession?) = tx { db ->
        db.execSQL(
            "INSERT INTO progress(itemId, time, duration, updatedAt, dirty, version, finished) VALUES(?,?,?,?,1,1,0) " +
                "ON CONFLICT(itemId) DO UPDATE SET time=excluded.time, updatedAt=excluded.updatedAt, dirty=1, version=version+1, " +
                // Back inside the book it no longer counts as finished, even before the server confirms that
                "finished=CASE WHEN excluded.time < (CASE WHEN excluded.duration>0 THEN excluded.duration ELSE duration END) - ${ProgressState.END_S} THEN 0 ELSE finished END, " +
                "duration=CASE WHEN excluded.duration>0 THEN excluded.duration ELSE duration END",
            arrayOf<Any>(itemId, time, duration, at),
        )
        if (session != null) upsertSession(db, session)
    }

    override fun saveSession(session: ListenSession) = tx { upsertSession(it, session) }

    private fun upsertSession(db: SQLiteDatabase, s: ListenSession) {
        db.execSQL(
            "INSERT INTO sessions(id, itemId, startedAt, updatedAt, listened, startTime, time, closed) VALUES(?,?,?,?,?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET updatedAt=excluded.updatedAt, listened=excluded.listened, time=excluded.time, closed=excluded.closed",
            arrayOf<Any>(s.id, s.itemId, s.startedAt, s.updatedAt, s.listened, s.startTime, s.time, if (s.closed) 1 else 0),
        )
    }

    override fun sessions(itemId: String): List<ListenSession> =
        readableDatabase.rawQuery(
            "SELECT id, itemId, startedAt, updatedAt, listened, startTime, time, closed, sentUpdatedAt FROM sessions WHERE itemId=? ORDER BY startedAt, rowid",
            arrayOf(itemId),
        ).use { c ->
            c.map { ListenSession(it.getString(0), it.getString(1), it.getLong(2), it.getLong(3), it.getDouble(4), it.getDouble(5), it.getDouble(6), it.getInt(7) != 0, it.getLong(8)) }
        }

    override fun itemsWithUnsentSessions(): Set<String> =
        readableDatabase.rawQuery("SELECT DISTINCT itemId FROM sessions WHERE listened>=1 AND updatedAt>sentUpdatedAt", null).use { c ->
            c.map { it.getString(0) }.toSet()
        }

    override fun markSessionSent(id: String, sentUpdatedAt: Long) = tx {
        it.execSQL("UPDATE sessions SET sentUpdatedAt=? WHERE id=?", arrayOf<Any>(sentUpdatedAt, id))
    }

    override fun dropSession(id: String) = tx { it.execSQL("DELETE FROM sessions WHERE id=?", arrayOf<Any>(id)) }

    override fun cleanSessions(olderThan: Long) = tx {
        it.execSQL(
            "DELETE FROM sessions WHERE (sentUpdatedAt>=updatedAt OR listened<1) AND (closed=1 OR updatedAt<?) " +
                "AND itemId NOT IN (SELECT itemId FROM progress WHERE dirty=1)",
            arrayOf<Any>(olderThan),
        )
    }

    override fun commitSynced(itemId: String, expectVersion: Long, server: ServerProgress): Boolean = tx { db ->
        val old = progressIn(db, itemId)
        // Signed out and deleted in the meantime. An empty row would count as a synced position 0 later
        if (old == null && expectVersion > 0) return@tx false
        val clean = (old?.version ?: 0L) == expectVersion
        val cv = ContentValues().apply {
            put("itemId", itemId)
            put("time", old?.time ?: 0.0)
            put("duration", if ((old?.duration ?: 0.0) > 0) old!!.duration else server.duration)
            put("updatedAt", old?.updatedAt ?: 0L)
            put("dirty", if (clean) 0 else if (old?.dirty == true) 1 else 0)
            put("version", old?.version ?: 0L)
            put("baseTime", server.time)
            put("baseLastUpdate", server.lastUpdate)
            put("finished", if (clean) server.finished.int() else (old?.finished ?: false).int())
        }
        db.insertWithOnConflict("progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        forgetSync(db, itemId)
        clean
    }

    override fun adoptServer(itemId: String, expectVersion: Long, server: ServerProgress, noteAt: Long?): Boolean = tx { db ->
        val old = progressIn(db, itemId)
        if ((old?.version ?: 0L) != expectVersion || old?.dirty == true) return@tx false
        if (noteAt != null) addHistory(itemId, noteAt, server.time, old?.time ?: 0.0, Note.FROM_SERVER)
        val cv = ContentValues().apply {
            put("itemId", itemId)
            put("time", server.time)
            put("duration", if (server.duration > 0) server.duration else (old?.duration ?: 0.0))
            put("updatedAt", server.lastUpdate)
            put("dirty", 0)
            put("version", old?.version ?: 0L)
            put("baseTime", server.time)
            put("baseLastUpdate", server.lastUpdate)
            put("finished", server.finished.int())
        }
        db.insertWithOnConflict("progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        forgetSync(db, itemId)
        true
    }

    override fun conflict(itemId: String): Conflict? = conflicts("WHERE itemId=?", arrayOf(itemId)).firstOrNull()

    override fun conflicts(): List<Conflict> = conflicts("", null)

    private fun conflicts(where: String, args: Array<String>?): List<Conflict> =
        readableDatabase.rawQuery("SELECT itemId, phoneTime, time, duration, lastUpdate, finished FROM conflicts $where", args).use { c ->
            c.map { Conflict(it.getString(0), it.getDouble(1), ServerProgress(it.getDouble(2), it.getDouble(3), it.getLong(4), it.getInt(5) != 0)) }
        }

    override fun saveConflict(conflict: Conflict) = tx { db ->
        val s = conflict.server
        db.execSQL(
            "INSERT OR REPLACE INTO conflicts(itemId, phoneTime, time, duration, lastUpdate, finished) VALUES(?,?,?,?,?,?)",
            arrayOf<Any>(conflict.itemId, conflict.phoneTime, s.time, s.duration, s.lastUpdate, s.finished.int()),
        )
    }

    override fun dropConflict(itemId: String) = tx { it.execSQL("DELETE FROM conflicts WHERE itemId=?", arrayOf<Any>(itemId)) }

    override fun settle(itemId: String, server: ServerProgress) = tx { db ->
        db.execSQL("UPDATE progress SET baseTime=?, baseLastUpdate=? WHERE itemId=?", arrayOf<Any>(server.time, server.lastUpdate, itemId))
        db.execSQL("DELETE FROM conflicts WHERE itemId=?", arrayOf<Any>(itemId))
    }

    override fun sent(itemId: String): List<Double> =
        readableDatabase.rawQuery("SELECT time FROM sent WHERE itemId=?", arrayOf(itemId)).use { c -> c.map { it.getDouble(0) } }

    override fun addSent(itemId: String, time: Double) = tx { it.execSQL("INSERT OR IGNORE INTO sent(itemId, time) VALUES(?,?)", arrayOf<Any>(itemId, time)) }

    override fun clearSent(itemId: String) = tx { it.execSQL("DELETE FROM sent WHERE itemId=?", arrayOf<Any>(itemId)) }

    private fun forgetSync(db: SQLiteDatabase, itemId: String) {
        db.execSQL("DELETE FROM conflicts WHERE itemId=?", arrayOf<Any>(itemId))
        db.execSQL("DELETE FROM sent WHERE itemId=?", arrayOf<Any>(itemId))
    }

    override fun addHistory(itemId: String, at: Long, time: Double, fromTime: Double?, note: Note) = tx { db ->
        db.execSQL(
            "INSERT INTO history(itemId, at, time, fromTime, note) VALUES(?,?,?,?,?)",
            arrayOf<Any?>(itemId, at, time, fromTime, note.key),
        )
        // Keep the latest 300 entries of each book
        db.execSQL(
            "DELETE FROM history WHERE itemId=? AND id NOT IN (SELECT id FROM history WHERE itemId=? ORDER BY id DESC LIMIT 300)",
            arrayOf<Any>(itemId, itemId),
        )
    }

    fun history(itemId: String, limit: Int = 300): List<HistoryEntry> =
        readableDatabase.rawQuery(
            "SELECT id, itemId, at, time, fromTime, note FROM history WHERE itemId=? ORDER BY id DESC LIMIT $limit",
            arrayOf(itemId),
        ).use { c ->
            c.map { HistoryEntry(it.getLong(0), it.getString(1), it.getLong(2), it.getDouble(3), if (it.isNull(4)) null else it.getDouble(4), Note.of(it.getString(5))) }
        }

    // ---- Statistics ----

    override fun addHeard(day: String, seconds: Double) = tx { db ->
        db.execSQL(
            "INSERT INTO heard(day, seconds) VALUES(?,?) ON CONFLICT(day) DO UPDATE SET seconds=seconds+excluded.seconds",
            arrayOf<Any>(day, seconds),
        )
    }

    fun heardDays(): Map<String, Double> = dayMap("heard")

    fun serverDays(): Map<String, Double> = dayMap("server_days")

    /** Replaces the server's statistics, which always arrive as a whole. */
    fun saveServerDays(days: Map<String, Double>) = tx { db ->
        db.execSQL("DELETE FROM server_days")
        for ((day, seconds) in days) db.execSQL("INSERT OR REPLACE INTO server_days(day, seconds) VALUES(?,?)", arrayOf<Any>(day, seconds))
    }

    private fun dayMap(table: String): Map<String, Double> =
        readableDatabase.rawQuery("SELECT day, seconds FROM $table", null).use { c ->
            val out = HashMap<String, Double>()
            while (c.moveToNext()) out[c.getString(0)] = c.getDouble(1)
            out
        }

    /** Books with a pending change or an unsent listening session. */
    fun pendingItems(): Set<String> =
        readableDatabase.rawQuery("SELECT itemId FROM progress WHERE dirty=1 UNION SELECT itemId FROM sessions WHERE listened>=1 AND updatedAt>sentUpdatedAt", null)
            .use { c -> c.map { it.getString(0) }.toSet() }

    // ---- Books ----

    /**
     * Takes over the list of a library. Tracks and chapters already loaded are kept; [staleBooks] names those the
     * server has changed since.
     */
    fun saveLibrary(libraryId: String, books: List<Book>) = tx { db ->
        db.execSQL("UPDATE books SET present=0 WHERE libraryId=?", arrayOf<Any>(libraryId))
        for (b in books) {
            db.execSQL(
                "INSERT INTO books(id, libraryId, title, author, narrator, series, duration, addedAt, changedAt, ebook, present) VALUES(?,?,?,?,?,?,?,?,?,?,1) " +
                    "ON CONFLICT(id) DO UPDATE SET libraryId=excluded.libraryId, title=excluded.title, author=excluded.author, " +
                    "narrator=excluded.narrator, series=excluded.series, duration=excluded.duration, addedAt=excluded.addedAt, changedAt=excluded.changedAt, ebook=excluded.ebook, present=1",
                arrayOf<Any>(b.id, b.libraryId, b.title, b.author, b.narrator, b.series, b.duration, b.addedAt, b.changedAt, b.ebook.int()),
            )
        }
        // Books gone from the server stay while they are downloaded or have a position the server does not know yet
        db.execSQL(
            "DELETE FROM books WHERE libraryId=? AND present=0 AND id NOT IN (SELECT itemId FROM files) AND id NOT IN (SELECT itemId FROM progress WHERE dirty=1)",
            arrayOf<Any>(libraryId),
        )
    }

    /** Stores one book with tracks and chapters. They count for the state the server's list last named. */
    fun saveBook(b: Book) = tx { db ->
        val tracks = JSONArray().apply {
            b.tracks.forEach {
                put(JSONObject().put("index", it.index).put("ino", it.ino).put("startOffset", it.startOffset).put("duration", it.duration)
                    .put("mimeType", it.mimeType).put("ext", it.ext).put("size", it.size))
            }
        }
        val chapters = JSONArray().apply {
            b.chapters.forEach { put(JSONObject().put("start", it.start).put("end", it.end).put("title", it.title)) }
        }
        db.execSQL(
            "INSERT INTO books(id, libraryId, title, author, narrator, series, duration, addedAt, tracks, chapters, changedAt, detailAt, ebook, present) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,1) " +
                "ON CONFLICT(id) DO UPDATE SET libraryId=excluded.libraryId, title=excluded.title, author=excluded.author, narrator=excluded.narrator, " +
                "series=excluded.series, duration=excluded.duration, addedAt=excluded.addedAt, tracks=excluded.tracks, chapters=excluded.chapters, detailAt=books.changedAt, ebook=excluded.ebook, present=1",
            arrayOf<Any>(b.id, b.libraryId, b.title, b.author, b.narrator, b.series, b.duration, b.addedAt, tracks.toString(), chapters.toString(), b.changedAt, b.changedAt, b.ebook.int()),
        )
    }

    fun book(id: String): Book? =
        readableDatabase.rawQuery("SELECT $BOOK_COLS FROM books WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.toBook() else null }

    /** Books whose stored tracks and chapters are older than the server's state (file replaced, chapters changed). */
    fun staleBooks(libraryId: String): List<String> =
        readableDatabase.rawQuery("SELECT id FROM books WHERE libraryId=? AND present=1 AND tracks IS NOT NULL AND detailAt != changedAt", arrayOf(libraryId))
            .use { c -> c.map { it.getString(0) } }

    fun books(libraryId: String): List<Book> =
        readableDatabase.rawQuery("SELECT $BOOK_COLS FROM books WHERE libraryId=?", arrayOf(libraryId)).use { c -> c.map { it.toBook() } }

    // ---- Downloads ----

    fun files(itemId: String): List<FileRow> =
        readableDatabase.rawQuery("SELECT $FILE_COLS FROM files WHERE itemId=? ORDER BY idx", arrayOf(itemId)).use { c ->
            c.map { it.toFile() }
        }

    fun allFiles(): List<FileRow> =
        readableDatabase.rawQuery("SELECT $FILE_COLS FROM files ORDER BY itemId, idx", null).use { c -> c.map { it.toFile() } }

    fun saveFile(f: FileRow) = tx { db ->
        db.execSQL(
            "INSERT OR REPLACE INTO files($FILE_COLS) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(f.itemId, f.ino, f.index, f.size, f.done, f.complete.int(), f.path, f.version.etag, f.version.modified),
        )
    }

    fun deleteAllFiles() = tx { it.execSQL("DELETE FROM files") }

    fun deleteFiles(itemId: String) = tx { it.execSQL("DELETE FROM files WHERE itemId=?", arrayOf<Any>(itemId)) }

    fun deleteFile(itemId: String, ino: String) = tx { it.execSQL("DELETE FROM files WHERE itemId=? AND ino=?", arrayOf<Any>(itemId, ino)) }

    // ---- Log ----

    fun log(at: Long, text: String) = tx { db ->
        db.execSQL("INSERT INTO log(at, text) VALUES(?,?)", arrayOf<Any>(at, text))
        db.execSQL("DELETE FROM log WHERE id NOT IN (SELECT id FROM log ORDER BY id DESC LIMIT 400)")
    }

    fun logLines(limit: Int = 400): List<LogLine> =
        readableDatabase.rawQuery("SELECT at, text FROM log ORDER BY id DESC LIMIT $limit", null).use { c -> c.map { LogLine(it.getLong(0), it.getString(1)) } }

    /** Deletes everything (signing out). The caller removes the files on disk. */
    fun wipe() = tx { db ->
        for (t in listOf("books", "progress", "sessions", "history", "files", "log", "heard", "server_days", "conflicts", "sent")) db.execSQL("DELETE FROM $t")
    }

    // ---- Helpers ----

    private fun progressIn(db: SQLiteDatabase, itemId: String): LocalProgress? =
        db.rawQuery("SELECT $PROGRESS_COLS FROM progress WHERE itemId=?", arrayOf(itemId)).use { if (it.moveToFirst()) it.toProgress() else null }

    private fun <T> tx(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        return db.transaction { block(db) }
    }

    private fun Cursor.toProgress() = LocalProgress(
        itemId = getString(0),
        time = getDouble(1),
        duration = getDouble(2),
        updatedAt = getLong(3),
        dirty = getInt(4) != 0,
        version = getLong(5),
        baseTime = if (isNull(6)) null else getDouble(6),
        baseLastUpdate = if (isNull(7)) null else getLong(7),
        finished = getInt(8) != 0,
    )

    private fun Cursor.toBook(): Book {
        val tracks = getString(8)?.let { JSONArray(it) }?.objects()?.map {
            Track(it.getInt("index"), it.getString("ino"), it.getDouble("startOffset"), it.getDouble("duration"), it.getString("mimeType"), it.getString("ext"), it.getLong("size"))
        }.orEmpty()
        val chapters = getString(9)?.let { JSONArray(it) }?.objects()?.map {
            Chapter(it.getDouble("start"), it.getDouble("end"), it.getString("title"))
        }.orEmpty()
        return Book(getString(0), getString(1), getString(2), getString(3), getString(4), getString(5), getDouble(6), getLong(7), tracks, chapters, getLong(10), getInt(11) != 0)
    }

    private fun Cursor.toFile() = FileRow(getString(0), getString(1), getInt(2), getLong(3), getLong(4), getInt(5) != 0, getString(6), FileVersion(getString(7), getString(8)))

    private fun <T> Cursor.map(f: (Cursor) -> T): List<T> {
        val out = ArrayList<T>(count)
        while (moveToNext()) out += f(this)
        return out
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun Boolean.int() = if (this) 1 else 0

    private companion object {
        const val FILE_COLS = "itemId, ino, idx, size, done, complete, path, etag, modified"
        const val PROGRESS_COLS = "itemId, time, duration, updatedAt, dirty, version, baseTime, baseLastUpdate, finished"
        const val BOOK_COLS = "id, libraryId, title, author, narrator, series, duration, addedAt, tracks, chapters, changedAt, ebook"
    }
}
