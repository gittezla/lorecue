package io.github.gittezla.lorecue.net

import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Days
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.Ids
import io.github.gittezla.lorecue.core.ListenSession
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.core.Track
import org.json.JSONArray
import org.json.JSONObject

data class Library(val id: String, val name: String)

/** The sign-in. [server] is the address it belongs to, empty if an older version of the app stored it. */
data class Tokens(val access: String, val refresh: String, val userId: String, val username: String, val server: String = "")

data class DeviceInfo(val deviceId: String, val manufacturer: String, val model: String, val sdk: Int, val clientVersion: String)

/** Reads and writes the JSON of Audiobookshelf. Has no network of its own, so it can be tested alone. */
object AbsJson {

    /** Answer of `POST /login` and `POST /auth/refresh`. */
    fun tokens(body: String, oldRefresh: String? = null): Tokens {
        val user = JSONObject(body).getJSONObject("user")
        val refresh = user.optString("refreshToken").takeIf { it.isNotEmpty() && it != "null" } ?: oldRefresh
            ?: throw IllegalStateException("The answer holds no renewal token")
        return Tokens(user.getString("accessToken"), refresh, user.getString("id"), user.optString("username"))
    }

    /**
     * Audiobook positions from `GET /api/me`. Podcast episodes are left out. An answer without the list is an error. Read
     * as "no positions" it would set every book back to the beginning. A single entry without a position is left out.
     */
    fun allProgress(body: String): Map<String, ServerProgress> {
        val list = JSONObject(body).getJSONArray("mediaProgress")
        val out = HashMap<String, ServerProgress>()
        for (o in list.objects()) {
            if (!o.isNull("episodeId") && o.optString("episodeId").isNotEmpty()) continue
            runCatching { out[o.getString("libraryItemId")] = progress(o) }
        }
        return out
    }

    fun progress(body: String): ServerProgress = progress(JSONObject(body))

    private fun progress(o: JSONObject) = ServerProgress(
        time = o.getDouble("currentTime").also { check(it.isFinite()) { "The server names no position" } },
        duration = o.optDouble("duration", 0.0).finiteOr(0.0),
        lastUpdate = o.optLong("lastUpdate", 0),
        finished = o.optBoolean("isFinished", false),
    )

    /** Book libraries from `GET /api/libraries`. */
    fun libraries(body: String): List<Library> =
        JSONObject(body).getJSONArray("libraries").objects()
            .filter { it.optString("mediaType") == "book" }
            .map { Library(it.getString("id"), it.optString("name")) }

    /**
     * Items of a library from `GET /api/libraries/<id>/items?minified=1`, audiobooks and e-books. Items whose files are
     * missing on the server and items with neither audio nor an e-book are left out.
     */
    fun items(body: String): List<Book> =
        JSONObject(body).getJSONArray("results").objects()
            .filter { it.optString("mediaType") == "book" && !it.optBoolean("isMissing", false) && Ids.ok(it.optString("id")) }
            .map { book(it) }
            .filter { it.hasAudio || it.ebook }

    /** One item with tracks and chapters from `GET /api/items/<id>?expanded=1`. */
    fun item(body: String): Book = book(JSONObject(body))

    private fun book(o: JSONObject): Book {
        val media = o.getJSONObject("media")
        val meta = media.optJSONObject("metadata") ?: JSONObject()
        val tracks = media.optJSONArray("tracks")?.objects()?.mapIndexed { i, t ->
            val fileMeta = t.optJSONObject("metadata") ?: JSONObject()
            Track(
                index = i,
                ino = Ids.checked(t.getString("ino")),
                startOffset = t.optDouble("startOffset", 0.0).finiteOr(0.0),
                duration = t.optDouble("duration", 0.0).finiteOr(0.0),
                mimeType = t.optString("mimeType"),
                ext = Ids.ext(fileMeta.optString("ext")),
                size = fileMeta.optLong("size", 0),
            )
        }.orEmpty()
        val chapters = media.optJSONArray("chapters")?.objects()?.map {
            Chapter(it.optDouble("start", 0.0).finiteOr(0.0), it.optDouble("end", 0.0).finiteOr(0.0), it.optString("title"))
        }.orEmpty()
        // The list has the author as "authorName", a single item as a list "authors"
        val author = meta.text("authorName").ifEmpty {
            meta.optJSONArray("authors")?.objects()?.joinToString(", ") { it.optString("name") }.orEmpty()
        }
        val narrator = meta.text("narratorName").ifEmpty {
            meta.optJSONArray("narrators")?.let { a -> (0 until a.length()).joinToString(", ") { a.optString(it) } }.orEmpty()
        }
        val series = meta.text("seriesName").ifEmpty {
            meta.optJSONArray("series")?.objects()?.joinToString(", ") { s ->
                val seq = s.text("sequence")
                if (seq.isEmpty()) s.optString("name") else "${s.optString("name")} #$seq"
            }.orEmpty()
        }
        return Book(
            id = Ids.checked(o.getString("id")),
            libraryId = o.optString("libraryId"),
            title = meta.text("title").ifEmpty { "Untitled" },
            author = author,
            narrator = narrator,
            series = series,
            duration = media.optDouble("duration", 0.0).finiteOr(0.0),
            addedAt = o.optLong("addedAt", 0),
            tracks = tracks,
            chapters = chapters,
            changedAt = o.optLong("updatedAt", 0),
            // The list says "ebookFormat", a single item has the file itself
            ebook = media.text("ebookFormat").isNotEmpty() || media.optJSONObject("ebookFile") != null,
        )
    }

    /** Body for `PATCH /api/me/progress/<id>`. isFinished is never sent: the server works it out from the position. */
    fun progressPatch(time: Double, duration: Double, lastUpdate: Long): String {
        val o = JSONObject().put("currentTime", time).put("lastUpdate", lastUpdate)
        if (duration > 0) {
            o.put("duration", duration)
            o.put("progress", (time / duration).coerceIn(0.0, 1.0))
        }
        return o.toString()
    }

    /** Listening time per day from `GET /api/me/listening-stats` (field `days`, seconds per "2026-12-07"). */
    fun listeningDays(body: String): Map<String, Double> {
        val days = JSONObject(body).optJSONObject("days") ?: return emptyMap()
        val out = HashMap<String, Double>()
        for (day in days.keys()) {
            val seconds = days.optDouble(day, 0.0)
            if (Days.valid(day) && !seconds.isNaN() && seconds > 0) out[day] = seconds
        }
        return out
    }

    /** Body for `POST /api/session/local`. */
    fun session(s: ListenSession, book: Book?, userId: String, device: DeviceInfo): String =
        JSONObject()
            .put("id", s.id)
            .put("userId", userId)
            .put("libraryItemId", s.itemId)
            .put("episodeId", JSONObject.NULL)
            .put("mediaType", "book")
            .put("displayTitle", book?.title ?: "")
            .put("displayAuthor", book?.author ?: "")
            .put("duration", book?.duration ?: 0.0)
            .put("playMethod", 3)
            .put("mediaPlayer", "Lorecue (Media3)")
            // The day of the session for the server's statistics. Without it the server would use its own day and time zone
            .put("date", Days.of(s.startedAt))
            .put("dayOfWeek", Days.weekday(s.startedAt))
            .put("startedAt", s.startedAt)
            .put("updatedAt", s.updatedAt)
            .put("timeListening", Math.round(s.listened))
            .put("startTime", s.startTime)
            .put("currentTime", s.time)
            .put(
                "deviceInfo",
                JSONObject()
                    .put("deviceId", device.deviceId)
                    .put("manufacturer", device.manufacturer)
                    .put("model", device.model)
                    .put("sdkVersion", device.sdk)
                    .put("clientName", "Lorecue")
                    .put("clientVersion", device.clientVersion),
            )
            .toString()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

    private fun Double.finiteOr(fallback: Double) = if (isNaN() || isInfinite()) fallback else this
}
