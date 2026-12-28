package io.github.gittezla.lorecue.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.gittezla.lorecue.core.AiChoice
import io.github.gittezla.lorecue.core.AiModel
import io.github.gittezla.lorecue.core.AiModels
import io.github.gittezla.lorecue.core.AiProvider
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.core.Backup
import io.github.gittezla.lorecue.core.BackupBook
import io.github.gittezla.lorecue.core.BackupRules
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.core.Ids
import io.github.gittezla.lorecue.core.LocalProgress
import io.github.gittezla.lorecue.core.Lore
import io.github.gittezla.lorecue.core.LoreChapter
import io.github.gittezla.lorecue.core.LoreCharacter
import io.github.gittezla.lorecue.core.LoreRelation
import io.github.gittezla.lorecue.core.LoreTerm
import io.github.gittezla.lorecue.core.ReadAlong
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.core.ReadChapter
import io.github.gittezla.lorecue.core.ReadEntry
import io.github.gittezla.lorecue.core.ReadImage
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.core.ReadMark
import io.github.gittezla.lorecue.core.ReadState
import io.github.gittezla.lorecue.core.ReadStyle
import io.github.gittezla.lorecue.core.ServerFeatures
import io.github.gittezla.lorecue.core.Summaries
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.core.SummaryEstimate
import io.github.gittezla.lorecue.core.TermKind
import io.github.gittezla.lorecue.core.TextMove
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt

/** Reads the answers of the Lorecue server, see docs/api.md. */
object ReadJson {
    /** The list of texts. An answer without one is an error. Entries with a key that is no valid file name are left out. */
    fun entries(body: String): List<ReadEntry> = JSONObject(body).getJSONArray("books").objects().filter { Ids.ok(it.optString("key")) }.map { o ->
        ReadEntry(
            key = o.getString("key"),
            itemId = o.text("itemId"),
            title = o.text("title"),
            author = o.text("author"),
            timed = o.optBoolean("timed"),
            version = o.text("version"),
            sentences = o.optInt("sentences"),
            size = o.optLong("size"),
            images = o.optInt("images"),
            imageBytes = o.optLong("imageBytes"),
            knowledge = o.text("knowledgeVersion"),
            ebookItemId = o.text("ebookItemId"),
            readAlong = o.optJSONObject("readAlong")?.let { r ->
                ReadAlong.State.entries.firstOrNull { it.name.equals(r.text("state"), ignoreCase = true) }
                    ?.let { ReadAlong(it, r.optInt("percent").coerceIn(0, 100), r.optInt("secondsLeft").coerceAtLeast(0)) }
            },
            summaries = o.optJSONObject("summaries")?.let { r ->
                Summaries.State.entries.firstOrNull { it.name.equals(r.text("state"), ignoreCase = true) }
                    ?.let { Summaries(it, r.optInt("done").coerceAtLeast(0), r.optInt("chapters").coerceAtLeast(0), r.text("message"), r.text("job")) }
            },
        )
    }

    fun features(body: String): ServerFeatures = JSONObject(body).optJSONObject("features").let { o ->
        ServerFeatures(o?.optBoolean("ask") == true, SummaryAccess.entries.firstOrNull { it.name.equals(o?.text("summaries"), ignoreCase = true) } ?: SummaryAccess.NONE)
    }

    fun estimate(body: String): SummaryEstimate = JSONObject(body).let { o ->
        SummaryEstimate(
            usd = if (o.isNull("usd")) null else o.getDouble("usd"),
            tokens = o.optLong("inputTokens") + o.optLong("outputTokens"),
            model = o.text("model"),
            provider = o.text("providerName"),
            chapters = o.optInt("chapters"),
            leftOut = o.optJSONArray("leftOut")?.length() ?: 0,
            // Servers before 0.6.0 leave the limit to the app
            limit = o.optDouble("limit").takeIf { it > 0 } ?: if (o.isNull("usd")) (o.getLong("inputTokens") + o.getLong("outputTokens")) * 2.0 else maxOf(o.getDouble("usd") * 2, 0.5),
        )
    }

    fun ai(body: String): AiChoice = JSONObject(body).let { o ->
        val list = o.getJSONArray("providers")
        AiChoice(o.text("provider"), (0 until list.length()).map { i ->
            list.getJSONObject(i).let { AiProvider(it.text("id"), it.text("name"), it.optBoolean("ready"), it.text("model"), it.text("askModel")) }
        })
    }

    fun models(body: String): AiModels = JSONObject(body).let { o ->
        val list = o.getJSONArray("models")
        AiModels((0 until list.length()).map { i -> list.getJSONObject(i).let { AiModel(it.text("id"), if (it.isNull("usd")) null else it.getDouble("usd")) } }, o.optBoolean("novel"), o.text("suggested"))
    }

    /** The knowledge about a book whose text has [sentences] sentences. */
    fun knowledge(body: String, sentences: Int): Lore {
        val o = JSONObject(body)
        return Lore(
            key = o.text("key"),
            textVersion = o.text("textVersion"),
            language = o.text("language"),
            chapters = o.optJSONArray("chapters").objects().mapIndexed { i, c ->
                LoreChapter(
                    index = c.optInt("index", i),
                    title = c.text("title"),
                    from = c.optInt("from", 0),
                    until = c.optInt("until", 0),
                    summary = c.text("summary"),
                    characters = c.optJSONArray("characters").objects().map { p ->
                        LoreCharacter(p.text("name"), p.optJSONArray("aliases").strings(), p.text("role"), p.optBoolean("appears", true), p.text("events"), p.text("portrait"))
                    },
                    terms = c.optJSONArray("terms").objects().map { t -> LoreTerm(t.text("name"), t.optJSONArray("aliases").strings(), TermKind.of(t.text("kind")), t.text("text")) },
                    relations = c.optJSONArray("relations").objects().map { r -> LoreRelation(r.text("a"), r.text("kind"), r.text("b"), r.text("text")) }
                        .filter { it.a.isNotEmpty() && it.b.isNotEmpty() },
                )
            },
            sentences = sentences,
        )
    }

    fun book(body: String): ReadBook {
        val o = JSONObject(body)
        val paragraphs = o.getJSONArray("paragraphs")
        val count = paragraphs.length()
        val starts = IntArray(count)
        val heading = BooleanArray(count)
        val sentences = ArrayList<String>()
        val times = ArrayList<Double>()
        val styles = arrayOfNulls<IntArray>(count)
        val picture = IntArray(count) { -1 }
        val images = o.optJSONArray("images").objects().map { ReadImage(it.optInt("w"), it.optInt("h")) }
        for (p in 0 until count) {
            val a = paragraphs.getJSONObject(p)
            starts[p] = sentences.size
            heading[p] = a.optBoolean("heading")
            val s = a.optJSONArray("sentences") ?: JSONArray()
            val t = a.optJSONArray("times")
            // Where each sentence begins in the paragraph; one space goes between two
            val offsets = IntArray(s.length())
            var length = 0
            for (i in 0 until s.length()) {
                offsets[i] = length
                sentences += s.getString(i)
                times += t?.optDouble(i, -1.0)?.takeIf { !it.isNaN() } ?: -1.0
                length += s.getString(i).length + 1
            }
            // An image only counts if the paragraph has no text and the image exists
            if (s.length() == 0) picture[p] = a.optInt("image", -1).takeIf { it in images.indices && images[it].width > 0 && images[it].height > 0 } ?: -1
            if (!heading[p]) styles[p] = styles(a.optJSONArray("styles"), s, offsets)
        }
        return ReadBook(
            key = o.text("key"),
            itemId = o.text("itemId"),
            title = o.text("title"),
            version = o.text("version"),
            duration = o.optDouble("duration", 0.0).let { if (it.isNaN()) 0.0 else it },
            chapters = o.optJSONArray("chapters").objects().map { ReadChapter(it.text("title"), it.optInt("paragraph")) },
            paragraphStart = starts,
            heading = heading,
            sentences = sentences.toTypedArray(),
            times = times.toDoubleArray(),
            styles = styles,
            picture = picture,
            images = images,
        )
    }

    /** `[sentence, start, end, "i"|"b"|"bi"]` as triples within the paragraph. Runs outside their sentence are dropped. */
    private fun styles(list: JSONArray?, sentences: JSONArray, offsets: IntArray): IntArray? {
        if (list == null) return null
        val out = ArrayList<Int>()
        for (i in 0 until list.length()) {
            val run = list.optJSONArray(i) ?: continue
            val sentence = run.optInt(0, -1)
            if (sentence !in offsets.indices) continue
            val from = run.optInt(1, -1)
            val to = run.optInt(2, -1).coerceAtMost(sentences.getString(sentence).length)
            val kind = run.optString(3).let { (if ('i' in it) ReadStyle.ITALIC else 0) or (if ('b' in it) ReadStyle.BOLD else 0) }
            if (from in 0 until to && kind != 0) out += listOf(offsets[sentence] + from, offsets[sentence] + to, kind)
        }
        return if (out.isEmpty()) null else out.toIntArray()
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it).trim() }.filter { it.isNotEmpty() }

    private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name).trim()
}

/** How it goes on after [ReadStore.renew]. */
enum class Renewal {
    /** The new version is on the phone. */
    READY,

    /** It is here or on its way, but only counts once the book was closed and opened again. */
    REOPEN,

    /** It does not exist yet, or it could not be fetched. */
    LATER,
}

/**
 * The texts for reading and reading along: the list and the books from the Lorecue server, kept on the phone,
 * together with reading position, bookmarks and the look of the reader. A text fetched once stays readable when
 * the server cannot be reached.
 *
 * Reading position, bookmarks and questions are tied to sentence numbers. When a new version of a text arrives
 * ([save]), [TextMove] converts them.
 *
 * The sources fetch from the server and block; failures come as exceptions.
 */
class ReadStore(
    context: Context,
    private val listSource: () -> String,
    private val bookSource: (String) -> ByteArray,
    /** Fetches an image of a book (key, number). */
    private val imageSource: (String, Int) -> ByteArray = { _, _ -> throw IOException("no images") },
    /** Fetches the knowledge about a book as JSON. */
    private val loreSource: (String) -> ByteArray = { throw IOException("no knowledge") },
    /** Told what the server offers, whenever the list was fetched. */
    private val onFeatures: (ServerFeatures) -> Unit = {},
) {
    private val dir = File(context.filesDir, "texts").apply { mkdirs() }
    private val sp: SharedPreferences = context.getSharedPreferences("reading", Context.MODE_PRIVATE)
    private val listFile = File(dir, "list.json")

    /** How the reader looks. Stays when signing out. */
    val look = ReaderLook(sp, File(context.filesDir, "font/own"))

    @Volatile
    private var entries: Map<String, ReadEntry> = runCatching { ReadJson.entries(listFile.readText()) }.getOrDefault(emptyList()).associateBy { it.key }

    /** Keeps reading, replacing and converting a text apart. The server is never asked while it is held. */
    private val texts = Any()

    @Volatile
    private var memory: ReadBook? = null

    /**
     * The texts open in a reader, by reader. They are not replaced, their sentences would suddenly count differently
     * otherwise. Below a book there can be other readers, also with the same text.
     */
    private val holders = ConcurrentHashMap<Any, String>()

    private fun isOpen(key: String) = holders.containsValue(key)

    /** Keeps reading, changing and writing a position or a bookmark together. Only ever held for a moment, the reader waits for it. */
    private val places = Any()

    /**
     * Goes up whenever the user signs out or changes the server. What was asked for before that belongs to the old
     * account and is not stored any more.
     */
    @Volatile
    var generation = 0
        private set
    private var listLoadedAt = 0L

    /** A new version waiting for the reader to close: key, version and text. */
    @Volatile
    private var waiting: Triple<String, String, ByteArray>? = null

    // ---- List ----

    fun all(): List<ReadEntry> = entries.values.sortedBy { it.title.lowercase() }

    fun entry(key: String): ReadEntry? = entries[key]

    /** The text that belongs to an Audiobookshelf item, audiobook or e-book. Null if the Lorecue server has none. */
    fun entryForItem(itemId: String): ReadEntry? =
        if (itemId.isEmpty()) null else entries.values.run { firstOrNull { it.itemId == itemId } ?: firstOrNull { it.ebookItemId == itemId } }

    fun cached(key: String): Boolean = file(key).length() > 0

    /** Fetches the list if it is older than [maxAgeMs]. Blocks; without a connection the old list stays. */
    fun refreshList(maxAgeMs: Long = 0): Boolean {
        if (System.currentTimeMillis() - listLoadedAt < maxAgeMs) return false
        val asked = generation
        return runCatching {
            val body = listSource()
            val new = ReadJson.entries(body).associateBy { it.key }
            val features = ReadJson.features(body)
            synchronized(texts) {
                if (asked != generation) return false
                // With a full storage the new list still counts until the app is closed, and is fetched again soon
                val kept = runCatching { replace(listFile) { it.writeText(body) } }.isSuccess
                entries = new
                if (kept) listLoadedAt = System.currentTimeMillis()
                onFeatures(features)
            }
            true
        }.getOrDefault(false)
    }

    internal fun setEntries(list: List<ReadEntry>) {
        entries = list.associateBy { it.key }
    }

    /** Writes a file completely or not at all. If the process ends halfway, the old one stays. */
    private fun replace(file: File, write: (File) -> Unit) {
        val tmp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
        try {
            write(tmp)
            // The old file only goes once the content of the new one has really reached the storage
            FileOutputStream(tmp, true).use { it.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    // ---- Books ----

    private fun file(key: String) = File(dir, "$key.json.gz")
    private fun versionFile(key: String) = File(dir, "$key.version")

    /**
     * The text of a book. Blocks. If the stored one is current it comes from the phone, otherwise it is fetched. If
     * that fails, an older stored text still counts. A damaged one is fetched again. null if there is none.
     */
    fun load(key: String): ReadBook? {
        memory?.takeIf { it.key == key && current(key) }?.let { return it }
        if (!cached(key) || !current(key)) runCatching { fetch(key) }
        loadLocal(key)?.let { return it }
        if (!cached(key)) return null
        // The file is damaged. Without its version it counts as out of date and is fetched again, now or later
        versionFile(key).delete()
        runCatching { fetch(key) }
        return loadLocal(key)
    }

    private fun fetch(key: String) {
        val asked = generation
        val version = entries[key]?.version.orEmpty()
        save(key, fetchBook(key, version), version, asked)
    }

    /** The text from the server, or the one already fetched that waited for the reader to close. */
    private fun fetchBook(key: String, version: String): ByteArray =
        waiting?.takeIf { it.first == key && it.second == version }?.third ?: bookSource(key)

    /**
     * The server already works with another version of this text (status 409): fetch list and text again. Blocks. An
     * open text stays as it is, the new one is then ready for the next opening.
     */
    fun renew(key: String): Renewal {
        if (!refreshList() || key !in entries || (cached(key) && current(key))) return Renewal.LATER
        if (!isOpen(key)) {
            prefetch(key)
            if (cached(key) && current(key)) return Renewal.READY
        }
        // The book may have been opened while fetching
        if (!isOpen(key)) return Renewal.LATER
        val version = entries[key]?.version.orEmpty()
        val asked = generation
        runCatching {
            val text = fetchBook(key, version)
            // Signed out while it was on its way: it belongs to nobody any more
            synchronized(texts) { if (asked == generation) waiting = Triple(key, version, text) }
        }
        return Renewal.REOPEN
    }

    /**
     * Like [load], for the reader: this version stays on the phone until [close]. If there is a text already, opening
     * waits for a newer one for [patienceMs] at most. [holder] is the reader that opens it.
     */
    fun open(key: String, patienceMs: Long = PATIENCE_MS, holder: Any = this): ReadBook? {
        close(holder)
        val old = cached(key) && !current(key)
        if (old) {
            Thread({ runCatching { fetch(key) } }, "lorecue-text").apply { start() }.join(patienceMs)
        } else {
            load(key)
        }
        fun take() = synchronized(texts) { loadLocal(key)?.also { holders[holder] = key } }
        // If the old version is damaged, [load] fetches it anew. Without an old one that has just been tried
        return take() ?: if (old) load(key)?.let { take() } else null
    }

    /** This reader is closed: a new version may replace its text again. */
    fun close(holder: Any = this) {
        holders.remove(holder)
    }

    /** The text as it is on the phone, without asking the server. Blocks; null if it is missing. */
    fun loadLocal(key: String): ReadBook? = memory?.takeIf { it.key == key } ?: synchronized(texts) {
        memory?.takeIf { it.key == key } ?: read(key)?.takeIf { settled(key, it) }?.also { memory = it }
    }

    /**
     * If [save] broke off, the new text is here with the numbers of the old one. Without a network nobody calls [save]
     * again, so this converts them by their wording. Where nothing is left to do it changes nothing. false if it could
     * not be stored, and the text is not shown then.
     */
    private fun settled(key: String, text: ReadBook): Boolean {
        val mine = own(key)
        if (mine.empty || text.version == version(key)) return true
        val moved = TextMove.moved(null, text, mine)
        return runCatching {
            setJump(key, TextMove.moved(null, text, jump(key)))
            if (moved != mine) write(key, moved)
        }.isSuccess
    }

    private fun read(key: String): ReadBook? = if (!cached(key)) null else runCatching { ReadJson.book(unzip(file(key))) }.getOrNull()

    private fun unzip(file: File): String = GZIPInputStream(file.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) }

    /**
     * Fetches text, images and knowledge if they are missing or out of date. Blocks, failures stay quiet. Returns false
     * if there is no point in asking for more right now, because the server does not answer or nobody is signed in.
     */
    fun prefetch(key: String): Boolean {
        val asked = generation
        val e = entries[key] ?: return true
        if (!cached(key) || !current(key)) {
            if (!attempt { fetchBook(key, e.version).let { json -> ifListed(key) { save(key, json, e.version, asked) } } }) return false
        }
        if (cached(key) && current(key)) for (i in 0 until e.images) {
            if (!attempt { fetchImage(key, i) }) return false
            // The texts were removed in the meantime, and this image came too late for that
            if (key !in entries) imageFile(key, i).delete()
        }
        return fetchLore(key)
    }

    /** A single missing text or image does not hold up the others, a server that is gone does. */
    private fun attempt(work: () -> Unit): Boolean = try {
        work()
        true
    } catch (_: AuthException) {
        false
    } catch (_: ApiException) {
        true
    } catch (_: IOException) {
        false
    } catch (_: Exception) {
        true
    }

    /** Stores what was fetched, unless the user signed out or removed the server while it was on its way. */
    private fun ifListed(key: String, store: () -> Unit) = synchronized(texts) { if (key in entries) store() }

    /** The texts that are not completely on the phone, with roughly the bytes still to fetch. */
    fun missing(): List<Pair<ReadEntry, Long>> = all().filter { !complete(it.key) }.map { e ->
        val text = cached(e.key) && current(e.key)
        e to (if (text) 0 else e.size) + (if (text && imagesCached(e.key)) 0 else e.imageBytes)
    }

    // ---- Book knowledge ----

    private fun loreFile(key: String) = File(dir, "$key.knowledge.gz")
    private fun loreVersionFile(key: String) = File(dir, "$key.knowledge.version")

    /** The knowledge is on the phone in the server's version, or the server has none. */
    fun loreCurrent(key: String): Boolean {
        val wanted = entries[key]?.knowledge.orEmpty()
        return wanted.isEmpty() || (loreFile(key).length() > 0 && runCatching { loreVersionFile(key).readText() }.getOrNull() == wanted)
    }

    /** Returns the same as [prefetch]. */
    private fun fetchLore(key: String): Boolean {
        val wanted = entries[key]?.knowledge.orEmpty()
        // New knowledge does not fit an old text, its chapters end at other sentences
        if (wanted.isEmpty() || loreCurrent(key) || !current(key)) return true
        val asked = generation
        return attempt { loreSource(key).let { json -> ifListed(key) { saveLore(key, json, wanted, asked) } } }
    }

    internal fun saveLore(key: String, json: ByteArray, version: String, asked: Int = generation) {
        ReadJson.knowledge(json.toString(Charsets.UTF_8), 0)
        synchronized(texts) {
            if (asked != generation) return
            replace(loreFile(key)) { tmp -> GZIPOutputStream(tmp.outputStream()).use { it.write(json) } }
            replace(loreVersionFile(key)) { it.writeText(version) }
        }
    }

    /**
     * The knowledge about a text. Blocks: if it is missing or out of date it is fetched, and if that does not work
     * the stored one still counts. When the server has none any more, the stored one goes too.
     */
    fun lore(key: String): Lore? {
        val e = entries[key]
        if (e != null && e.knowledge.isEmpty()) {
            loreFile(key).delete()
            loreVersionFile(key).delete()
            return null
        }
        fetchLore(key)
        return loreLocal(key)
    }

    /** Does the server have knowledge about this text? */
    fun hasLore(key: String): Boolean = entries[key]?.knowledge?.isNotEmpty() == true

    /**
     * The knowledge as it is on the phone. Blocks. null if there is none, or if it belongs to another version of the
     * text: its chapter ends would be wrong then, and with them the spoiler limit.
     */
    fun loreLocal(key: String): Lore? {
        if (loreFile(key).length() == 0L) return null
        val text = loadLocal(key) ?: return null
        return runCatching { ReadJson.knowledge(unzip(loreFile(key)), text.sentences.size) }.getOrNull()?.takeIf { it.fits(text) }
    }

    /** Fetches the knowledge about all texts that are on the phone. Blocks, failures stay quiet. */
    fun refreshLore() {
        for (e in entries.values) if (cached(e.key)) fetchLore(e.key)
    }

    // ---- Images ----

    internal fun imageFile(key: String, index: Int) = File(dir, "$key.image$index")

    /** An image of a book as a file. Blocks and fetches it if it is missing. null if that does not work. */
    fun image(key: String, index: Int): File? = runCatching { fetchImage(key, index) }.getOrNull()

    /** Like [image], but says why it did not work. */
    private fun fetchImage(key: String, index: Int): File? {
        val file = imageFile(key, index)
        if (file.length() > 0) return file
        val asked = generation
        val bytes = imageSource(key, index)
        if (bytes.isEmpty()) return null
        synchronized(texts) {
            if (asked != generation) return null
            replace(file) { it.writeBytes(bytes) }
        }
        return file
    }

    /** The text is on the phone in the server's version, with its images and the knowledge. */
    fun complete(key: String): Boolean = cached(key) && current(key) && imagesCached(key) && loreCurrent(key)

    fun imagesCached(key: String): Boolean {
        val e = entries[key] ?: return true
        return (0 until e.images).all { imageFile(key, it).length() > 0 }
    }

    /** The text on the phone is the version from the list, or the list does not have the book. */
    fun current(key: String): Boolean {
        val wanted = entries[key]?.version ?: return true
        return version(key) == wanted
    }

    /** Version of the text on the phone, empty without. */
    fun version(key: String): String = runCatching { versionFile(key).readText() }.getOrDefault("")

    /** Stores a text and converts the user's own data to it. While the text is open, the old version stays. */
    internal fun save(key: String, json: ByteArray, version: String, asked: Int = generation) = synchronized(texts) {
        if (asked != generation || (isOpen(key) && cached(key))) return@synchronized
        val new = ReadJson.book(json.toString(Charsets.UTF_8))
        // Every place would end up at the beginning and stay there
        check(new.sentences.isNotEmpty()) { "The text is empty" }
        val changed = version(key) != version
        val mine = own(key)
        val old = if (changed && !mine.empty) read(key) else null
        // First the wording from the old text. If it breaks off after that, the second attempt still finds the right place
        if (old != null) {
            setJump(key, TextMove.worded(old, jump(key)))
            write(key, TextMove.worded(old, mine))
        }
        replace(file(key)) { tmp -> GZIPOutputStream(tmp.outputStream()).use { it.write(json) } }
        if (changed && !mine.empty) {
            setJump(key, TextMove.moved(old, new, jump(key)))
            write(key, TextMove.moved(old, new, mine))
        }
        // The images of the old version do not belong to a new one
        if (changed) dir.listFiles { f -> f.name.startsWith("$key.image") }?.forEach { it.delete() }
        replace(versionFile(key)) { it.writeText(version) }
        if (waiting?.first == key) waiting = null
        if (memory?.key == key) memory = null
    }

    /** Deletes the text of a book from the phone. Reading position, bookmarks and questions stay. */
    fun drop(key: String) = synchronized(texts) {
        if (isOpen(key)) return@synchronized
        if (memory?.key == key) memory = null
        dir.listFiles { f -> f.name.startsWith("$key.") && !f.name.endsWith(CHAT_FILE) }?.forEach { it.delete() }
    }

    fun usedBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0

    // ---- Reading position and bookmarks ----

    fun position(key: String): ReadMark? = sp.getString("pos.$key", null)?.let { mark(JSONObject(it)) }

    fun setPosition(key: String, sentence: Int, time: Double = -1.0, at: Long = System.currentTimeMillis()) = synchronized(places) {
        sp.edit { putString("pos.$key", json(ReadMark(sentence, at, time, wordsAt(key, sentence))).toString()) }
    }

    /** The wording from a sentence on if the text is in memory; otherwise [save] takes it from the old file. */
    private fun wordsAt(key: String, sentence: Int): String = memory?.takeIf { it.key == key }?.let { TextMove.words(it, sentence) }.orEmpty()

    /** The way back and the limit after a jump in the reader. */
    fun jump(key: String): ReadJump = runCatching {
        JSONObject(sp.getString("jump.$key", null) ?: return ReadJump.NONE).let { ReadJump(it.getInt("back"), it.getInt("limit"), it.getInt("turns"), it.optString("backWords"), it.optString("limitWords")) }
    }.getOrDefault(ReadJump.NONE)

    fun setJump(key: String, jump: ReadJump) = sp.edit {
        if (!jump.open) {
            remove("jump.$key")
            return@edit
        }
        val o = JSONObject().put("back", jump.back).put("limit", jump.limit).put("turns", jump.turns)
        if (jump.backWords.isNotEmpty()) o.put("backWords", jump.backWords)
        if (jump.limitWords.isNotEmpty()) o.put("limitWords", jump.limitWords)
        putString("jump.$key", o.toString())
    }

    /** Audio time of an audiobook's reading position if it was read somewhere else after the last listening, else null. */
    fun readAheadFor(itemId: String, progress: LocalProgress?): Double? =
        entryForItem(itemId)?.let { ReadState.readAhead(position(it.key), progress) }

    fun bookmarks(key: String): List<ReadMark> {
        val a = JSONArray(sp.getString("marks.$key", null) ?: return emptyList())
        return (0 until a.length()).map { mark(a.getJSONObject(it)) }.sortedBy { it.sentence }
    }

    /** Sets or removes a bookmark at a sentence. Returns true if it is set now. */
    fun toggleBookmark(key: String, sentence: Int): Boolean = synchronized(places) {
        val old = bookmarks(key)
        val set = old.none { it.sentence == sentence }
        val now = if (set) old + ReadMark(sentence, System.currentTimeMillis(), words = wordsAt(key, sentence)) else old.filter { it.sentence != sentence }
        sp.edit { putString("marks.$key", JSONArray().apply { now.forEach { put(json(it)) } }.toString()) }
        set
    }

    /**
     * Has everything reached the phone? Writes what did not fit the first time. Until then it is only in memory and would be
     * gone when the app is closed. Blocks.
     */
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun flush(): Boolean = sp.edit().commit()

    // ---- Questions about the book ----

    private fun chatFile(key: String) = File(dir, key + CHAT_FILE)

    /** The conversation about a book as JSON ([BookChat]), empty without. */
    fun chat(key: String): String = runCatching { chatFile(key).readText() }.getOrDefault("")

    fun setChat(key: String, body: String) {
        if (body.isEmpty()) chatFile(key).delete() else replace(chatFile(key)) { it.writeText(body) }
    }

    /**
     * Adds an answer to the conversation and keeps the last [kept]. false if somebody signed out or changed the server
     * since [asked] ([generation]).
     */
    internal fun appendTurn(key: String, turn: ChatTurn, kept: Int, asked: Int): Boolean = synchronized(texts) {
        if (asked != generation) return false
        val said = if (turn.words.isEmpty()) turn.copy(words = wordsAt(key, turn.until)) else turn
        setChat(key, BookChat.format((BookChat.parse(chat(key)) + said).takeLast(kept)))
        true
    }

    internal fun clearChat(key: String) = synchronized(texts) { setChat(key, "") }

    // ---- "Where was I?" ----

    /** The user wants to see the knowledge about the whole book, not only up to the position. Off for every book until it is chosen. */
    fun showsAll(key: String): Boolean = sp.getBoolean("all.$key", false)

    fun showAll(key: String, on: Boolean) = sp.edit { if (on) putBoolean("all.$key", true) else remove("all.$key") }

    /** When the offer "Where was I?" for this text was last dismissed, 0 = never. */
    fun recapClosedAt(key: String): Long = sp.getLong("recap.$key", 0)

    fun closeRecap(key: String, at: Long = System.currentTimeMillis()) = sp.edit { putLong("recap.$key", at) }

    // ---- Backup ----

    /** Reading positions, bookmarks and questions as they are on the phone now. */
    fun backup(): Backup {
        val chats = dir.list { _, name -> name.endsWith(CHAT_FILE) }.orEmpty().map { it.removeSuffix(CHAT_FILE) }
        val keys = sp.all.keys.filter { it.startsWith("pos.") || it.startsWith("marks.") }.map { it.substringAfter('.') } + chats
        return Backup(keys.toSortedSet().associateWith { own(it) }.filterValues { !it.empty })
    }

    private fun own(key: String) = BackupBook(position(key), bookmarks(key), BookChat.parse(chat(key)))

    /** Fails with [StorageFull] if it would be gone after a restart. */
    private fun writePlaces(key: String, book: BackupBook) = sp.change {
        book.position?.let { putString("pos.$key", json(it).toString()) }
        if (book.marks.isNotEmpty()) putString("marks.$key", JSONArray().apply { book.marks.forEach { put(json(it)) } }.toString())
    }

    private fun write(key: String, book: BackupBook) {
        writePlaces(key, book)
        if (book.turns.isNotEmpty()) setChat(key, BookChat.format(book.turns))
    }

    /** Adds what a backup has more of. Nothing is deleted, and only an older reading position is replaced. */
    fun restore(backup: Backup) {
        for ((key, book) in backup.books) synchronized(texts) {
            // The backup may come from another version of the text. If the text is not here yet, [save] converts it later
            val saved = read(key)?.let { TextMove.moved(null, it, book) } ?: book
            // Only now look at what is here. Somebody may be reading or asking while this runs
            synchronized(places) {
                val mine = own(key)
                val both = BackupRules.merge(mine, saved)
                writePlaces(key, BackupBook(both.position?.takeIf { it != mine.position }, both.marks.takeIf { it.size > mine.marks.size }.orEmpty()))
                if (both.turns.size > mine.turns.size) setChat(key, BookChat.format(both.turns))
            }
        }
    }

    private fun mark(o: JSONObject) = ReadMark(o.optInt("sentence"), o.optLong("at"), o.optDouble("time", -1.0), o.optString("words"))

    private fun json(m: ReadMark) = JSONObject().put("sentence", m.sentence).put("at", m.at)
        .apply { if (m.time >= 0) put("time", m.time); if (m.words.isNotEmpty()) put("words", m.words) }

    /** The Lorecue server was removed or changed: forget its texts. Reading positions, bookmarks and questions stay. */
    fun clearTexts() = synchronized(texts) {
        forget()
        dir.listFiles { f -> !f.name.endsWith(CHAT_FILE) }?.forEach { it.delete() }
    }

    /** Signing out: deletes texts, reading positions, bookmarks and questions. The look stays. */
    fun clear() = synchronized(texts) {
        forget()
        dir.listFiles()?.forEach { it.delete() }
        val personal = sp.all.keys.filter { k -> PERSONAL.any { k.startsWith(it) } }
        sp.change { personal.forEach { remove(it) } }
    }

    private fun forget() {
        generation++
        memory = null
        holders.clear()
        waiting = null
        entries = emptyMap()
        listLoadedAt = 0
    }

    private companion object {
        const val CHAT_FILE = ".questions.json"
        val PERSONAL = listOf("pos.", "marks.", "recap.", "jump.", "all.")

        /** So long the reader waits for a new version if there is a text already. */
        const val PATIENCE_MS = 3000L
    }
}

/** What a theme of the reader keeps. The line spacing counts in hundredths, so that two looks can be compared. */
data class ReaderTheme(
    val font: String, val fontSp: Int, val weight: Int, val spacing: Int, val margin: Int,
    val justify: Boolean, val hyphens: Boolean, val indent: Boolean, val page: String,
)

/** Ready-made themes. They change the size of things, and leave the font and the page colour alone. */
enum class ReadyTheme(private val fontSp: Int, private val weight: Int, private val spacing: Int, private val margin: Int) {
    COMPACT(15, 400, 130, 16), STANDARD(18, 400, 150, 24), LARGE(23, 400, 155, 24), EXTRA_LARGE(29, 500, 160, 16);

    fun on(theme: ReaderTheme) = theme.copy(fontSp = fontSp, weight = weight, spacing = spacing, margin = margin)
}

/** How the reader looks and behaves. */
class ReaderLook(private val sp: SharedPreferences, /** The file of a font the user added. */ val ownFontFile: File) {
    /** Text size in sp. */
    var fontSp: Int
        get() = sp.getInt("fontSp", 18).coerceIn(FONT_MIN, FONT_MAX)
        set(value) = sp.edit { putInt("fontSp", value.coerceIn(FONT_MIN, FONT_MAX)) }

    /** Line spacing as a multiple of the text size. */
    var spacing: Float
        get() = sp.getFloat("spacing", 1.5f).coerceIn(SPACING_MIN, SPACING_MAX)
        set(value) = sp.edit { putFloat("spacing", value.coerceIn(SPACING_MIN, SPACING_MAX)) }

    /** literata, serif, sans, dyslexic or own. */
    var font: String
        get() = sp.getString("font", null) ?: "literata"
        set(value) = sp.edit { putString("font", value) }

    /** Weight from 300 (light) and 400 (regular) to 700 (bold). */
    var weight: Int
        get() = sp.getInt("weight", 400).coerceIn(300, 700)
        set(value) = sp.edit { putInt("weight", value.coerceIn(300, 700)) }

    /** Name of the font the user added, empty without one. */
    var ownFontName: String
        get() = sp.getString("ownFontName", "").orEmpty()
        set(value) = sp.edit { putString("ownFontName", value) }

    /** Page colours: app, white, sepia, grey or black. */
    var page: String
        get() = sp.getString("page", "app").orEmpty()
        set(value) = sp.edit { putString("page", value) }

    /** Justified text, otherwise aligned to the start. */
    var justify: Boolean
        get() = sp.getBoolean("justify", false)
        set(value) = sp.edit { putBoolean("justify", value) }

    var hyphens: Boolean
        get() = sp.getBoolean("hyphens", true)
        set(value) = sp.edit { putBoolean("hyphens", value) }

    /** Paragraphs start with an indent instead of a gap. */
    var indent: Boolean
        get() = sp.getBoolean("indent", true)
        set(value) = sp.edit { putBoolean("indent", value) }

    /** Page margin on both sides in dp. */
    var margin: Int
        get() = sp.getInt("margin", 24).coerceIn(MARGIN_MIN, MARGIN_MAX)
        set(value) = sp.edit { putInt("margin", value.coerceIn(MARGIN_MIN, MARGIN_MAX)) }

    /** How the spoken sentence is shown: fill, colour, line, focus or off. */
    var mark: String
        get() = sp.getString("mark", "fill").orEmpty()
        set(value) = sp.edit { putString("mark", value) }

    /** The page fills the screen; the bars only come after a tap in the middle. */
    var fullPage: Boolean
        get() = sp.getBoolean("fullPage", true)
        set(value) = sp.edit { putBoolean("fullPage", value) }

    /** What the footer says: page, chapter, time_chapter, time_book, percent or off. */
    var progress: String
        get() = sp.getString("progress", "page").orEmpty()
        set(value) = sp.edit { putString("progress", value) }

    var clock: Boolean
        get() = sp.getBoolean("clock", false)
        set(value) = sp.edit { putBoolean("clock", value) }

    /** Pages slide in when turning. */
    var slide: Boolean
        get() = sp.getBoolean("slide", true)
        set(value) = sp.edit { putBoolean("slide", value) }

    /** Brightness in the reader from 1 to 100, -1 follows the phone. */
    var brightness: Int
        get() = sp.getInt("brightness", -1).coerceIn(-1, 100)
        set(value) = sp.edit { putInt("brightness", value.coerceIn(-1, 100)) }

    /** Learned reading pace in words per minute, for the time left without audio. */
    var wordsPerMinute: Int
        get() = sp.getInt("wpm", 230).coerceIn(80, 600)
        set(value) = sp.edit { putInt("wpm", value.coerceIn(80, 600)) }

    /** The hint about the tap in the middle was shown. */
    var fullPageHintShown: Boolean
        get() = sp.getBoolean("fullPageHint", false)
        set(value) = sp.edit { putBoolean("fullPageHint", value) }

    // ---- Themes ----

    /** The part of the look that a theme keeps, to read and to set. */
    var theme: ReaderTheme
        get() = ReaderTheme(font, fontSp, weight, (spacing * 100).roundToInt(), margin, justify, hyphens, indent, page)
        set(value) {
            font = value.font
            fontSp = value.fontSp
            weight = value.weight
            spacing = value.spacing / 100f
            margin = value.margin
            justify = value.justify
            hyphens = value.hyphens
            indent = value.indent
            page = value.page
        }

    /** The user's own themes by name, in the order they were saved. A broken entry is left out. */
    fun ownThemes(): List<Pair<String, ReaderTheme>> {
        val a = runCatching { JSONArray(sp.getString("themes", "[]")) }.getOrDefault(JSONArray())
        return (0 until a.length()).mapNotNull { i ->
            runCatching {
                a.getJSONObject(i).let { o ->
                    o.getString("name") to ReaderTheme(
                        o.getString("font"), o.getInt("fontSp"), o.getInt("weight"), o.getInt("spacing"), o.getInt("margin"),
                        o.getBoolean("justify"), o.getBoolean("hyphens"), o.getBoolean("indent"), o.getString("page"),
                    )
                }
            }.getOrNull()
        }
    }

    /** Keeps the present look under a name. A theme with this name is replaced and stays in its place. */
    fun saveTheme(name: String) {
        val old = ownThemes()
        writeThemes(if (old.any { it.first == name }) old.map { if (it.first == name) name to theme else it } else old + (name to theme))
    }

    fun deleteTheme(name: String) = writeThemes(ownThemes().filter { it.first != name })

    private fun writeThemes(list: List<Pair<String, ReaderTheme>>) = sp.edit {
        putString("themes", JSONArray().apply {
            for ((name, t) in list) put(
                JSONObject().put("name", name).put("font", t.font).put("fontSp", t.fontSp).put("weight", t.weight).put("spacing", t.spacing).put("margin", t.margin)
                    .put("justify", t.justify).put("hyphens", t.hyphens).put("indent", t.indent).put("page", t.page),
            )
        }.toString())
    }

    companion object {
        const val FONT_MIN = 11
        const val FONT_MAX = 36
        const val SPACING_MIN = 1.0f
        const val SPACING_MAX = 2.0f
        const val MARGIN_MIN = 8
        const val MARGIN_MAX = 48
    }
}
