package io.github.gittezla.lorecue.core

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** What a sync did. Everything except [Pushed] is shown to the user. */
sealed interface SyncEvent {
    val itemId: String

    /** The phone's position is now on the server. */
    data class Pushed(override val itemId: String, val time: Double) : SyncEvent

    /** The phone had nothing new, so the server's position was taken over. */
    data class Adopted(
        override val itemId: String,
        val from: Double,
        val to: Double,
        val serverAt: Long,
        /** First sync of this book, the phone had no position of its own yet. */
        val initial: Boolean,
    ) : SyncEvent

    /** Both sides moved on. Nothing was written, the user decides which position counts. */
    data class Conflict(override val itemId: String, val localTime: Double, val server: ServerProgress) : SyncEvent

    /** The server has another position, but the book is playing right now: nothing was changed. */
    data class Deferred(
        override val itemId: String,
        val localTime: Double,
        val server: ServerProgress,
    ) : SyncEvent
}

class SyncReport(val events: List<SyncEvent>, val failedItems: Int)

/**
 * Syncs positions between the phone and Audiobookshelf.
 *
 * Rules:
 * 1. If something was heard or moved on the phone since the last shared state and the server still has that state,
 *    the phone's position goes to the server.
 * 2. If the server has moved on as well, nobody can tell which position is wanted. Both go into the history and the
 *    user is asked ([SyncEvent.Conflict]). Until the answer ([settle]) nothing about this book is written to the
 *    server, not even listening sessions, because those move its position too.
 * 3. If the phone has nothing new and the server has another position, it is taken over, but never while the book
 *    is playing.
 * 4. Both sides are compared with the remembered shared state, not by their clocks. A wrong clock on either side
 *    therefore does not change the outcome.
 *
 * Before anything is written, the state of that one book is read again. The phone's position is written with
 * `PATCH /api/me/progress` and read back afterwards. It only counts as synced once the server confirms it.
 */
class SyncEngine(
    private val store: ProgressStore,
    private val api: ServerApi,
    private val wall: () -> Long,
    private val isPlaying: (String) -> Boolean = { false },
    private val log: (String) -> Unit = {},
    /** Title of a book for the log. */
    private val name: (String) -> String = { it },
) {
    private enum class Decision { PUSH, ASK, ADOPT, REBASE, DEFER, NONE }

    /** Books the server no longer knows, already noted in the log. */
    private val goneItems = ConcurrentHashMap.newKeySet<String>()

    /** Books missing on the server at the last sync. Their position stays pending, but retrying does not help. */
    val gone: Set<String> get() = goneItems

    /** The account has left the phone. What is noted belonged to its books. Only while no sync is running. */
    fun reset() = goneItems.clear()

    /**
     * Syncs all books. A network failure aborts ([IOException]), failures of single books are counted.
     * [onEvents] receives the events right after each book, so they are reported even if the connection breaks later.
     */
    @Throws(IOException::class)
    fun syncAll(onEvents: (List<SyncEvent>) -> Unit = {}): SyncReport {
        val server = api.allProgress()
        val ids = LinkedHashSet<String>()
        store.allProgress().forEach { ids += it.itemId }
        ids += store.itemsWithUnsentSessions()
        ids += server.keys
        val events = ArrayList<SyncEvent>()
        var failed = 0
        for (id in ids) {
            try {
                // The list is older the later the book comes. What is about to be written needs the state of this moment
                val done = syncItem(id, if (hasNews(id)) api.getProgress(id) else server[id])
                if (done.isNotEmpty()) onEvents(done)
                events += done
            } catch (e: AuthException) {
                throw e
            } catch (e: ApiException) {
                if (e.code == 404) {
                    noteGone(id)
                    continue
                }
                failed++
                log("Sync failed for ${name(id)}: ${e.message}")
            }
        }
        store.cleanSessions(wall() - SESSION_KEEP_MS)
        return SyncReport(events, failed)
    }

    /** Deleted on the server: trying again does not help. The position stays on the phone. */
    private fun noteGone(itemId: String) {
        store.dropConflict(itemId)
        store.clearSent(itemId)
        if (goneItems.add(itemId)) log("${name(itemId)} is no longer on the server, its position stays on the phone")
    }

    /** Syncs one book with a fresh state from the server. If the server no longer knows it, nothing happens. */
    @Throws(IOException::class)
    fun syncItem(itemId: String): List<SyncEvent> = try {
        syncItem(itemId, api.getProgress(itemId))
    } catch (e: ApiException) {
        if (e.code != 404) throw e
        noteGone(itemId)
        emptyList()
    }

    /**
     * The user's answer to a [SyncEvent.Conflict]: [seen] is the server's state the question was about. After that the
     * phone's position is sent, unless the server has moved on yet again. To go on at the server's position, move there
     * afterwards.
     */
    fun settle(itemId: String, seen: ServerProgress) = store.settle(itemId, seen)

    private fun unsent(itemId: String) = store.sessions(itemId).filter { it.listened >= MIN_LISTENED_S && it.updatedAt > it.sentUpdatedAt }

    private fun hasNews(itemId: String): Boolean =
        store.progress(itemId)?.let { it.dirty || !it.hasBase && it.time > 0 } == true || unsent(itemId).isNotEmpty()

    /** [s0] has to be fresh if the phone has something new, see [hasNews]. */
    @Throws(IOException::class)
    private fun syncItem(itemId: String, s0: ServerProgress?): List<SyncEvent> {
        val local = store.progress(itemId) ?: LocalProgress(itemId)
        val unsent = unsent(itemId)
        val serverTime = s0?.time ?: 0.0

        val decision = when {
            local.dirty || s0 == null && !local.hasBase && local.time > 0 -> if (s0 != null && isForeign(local, s0)) Decision.ASK else Decision.PUSH
            s0 == null && !local.hasBase || !differsFromBase(local, s0) -> Decision.NONE
            abs(serverTime - local.time) <= NEAR_S && (s0?.finished ?: false) == local.finished -> Decision.REBASE
            // One of our sessions moved the server and the connection broke before that was put right
            s0 != null && local.hasBase && isOwn(itemId, s0) -> Decision.PUSH
            isPlaying(itemId) -> Decision.DEFER
            else -> Decision.ADOPT
        }
        if (decision == Decision.ASK) return ask(local, s0!!)
        if (store.conflict(itemId) != null) store.dropConflict(itemId)

        if (s0 == null && (decision == Decision.ADOPT || decision == Decision.DEFER)) {
            // No state left on the server: if only that was deleted, the phone follows. If the whole book is gone, the position stays
            if (!api.hasItem(itemId)) throw ApiException(404, "The book is no longer on the server")
            goneItems -= itemId
            // Perhaps it was only missing in the list. Nothing goes back to 0 unless the server confirms it for this book
            api.getProgress(itemId)?.let { return syncItem(itemId, it) }
        }

        return when (decision) {
            Decision.PUSH -> push(local, s0, unsent)

            Decision.ADOPT -> {
                val target = s0 ?: ServerProgress(0.0, local.duration, 0, false)
                val initial = !local.hasBase && local.time == 0.0
                if (!store.adoptServer(itemId, local.version, target, if (initial) null else wall())) return emptyList()
                if (!initial) {
                    log("Took over the server position of ${name(itemId)}: ${TimeText.clock(local.time)} to ${TimeText.clock(target.time)}")
                }
                val adopted = SyncEvent.Adopted(itemId, local.time, target.time, target.lastUpdate, initial)
                // If this breaks off, the position was still taken over and has to be told
                runCatching { reportAside(itemId, s0, unsent) }.onFailure { if (it !is IOException) throw it }
                listOf(adopted)
            }

            Decision.REBASE -> {
                store.commitSynced(itemId, local.version, s0!!)
                reportAside(itemId, s0, unsent)
                emptyList()
            }

            // The sessions wait as well, they would move the server's position
            Decision.DEFER -> listOf(SyncEvent.Deferred(itemId, local.time, s0 ?: ServerProgress(0.0, local.duration, 0, false)))

            else -> {
                reportAside(itemId, s0, unsent)
                emptyList()
            }
        }
    }

    /** Sessions first, because the server may move its position to theirs. Then the position itself. */
    private fun push(local: LocalProgress, s0: ServerProgress?, unsent: List<ListenSession>): List<SyncEvent> {
        val itemId = local.itemId
        report(itemId, unsent)
        // Several sessions take a while. Somebody else may have written in the meantime
        val now = if (unsent.isEmpty()) s0 else api.getProgress(itemId)
        if (now != null && isForeign(local, now)) return ask(local, now)
        val duration = if (local.duration > 0) local.duration else (now?.duration ?: 0.0)
        store.addSent(itemId, local.time)
        api.patchProgress(itemId, local.time, duration, local.updatedAt)
        val confirmed = api.getProgress(itemId)
            ?: throw ApiException(0, "The server returned no position after writing")
        if (abs(confirmed.time - local.time) > EPS_S) {
            throw ApiException(0, "The server shows ${TimeText.clock(confirmed.time)} instead of ${TimeText.clock(local.time)}")
        }
        goneItems -= itemId
        store.commitSynced(itemId, local.version, confirmed)
        return listOf(SyncEvent.Pushed(itemId, local.time))
    }

    /** Every position that may end up on the server is noted first, in case the connection breaks. */
    private fun report(itemId: String, sessions: List<ListenSession>) {
        for (s in sessions) {
            store.addSent(itemId, s.time)
            if (api.postSession(s)) store.markSessionSent(s.id, s.updatedAt) else store.dropSession(s.id)
        }
    }

    /**
     * Reports sessions while [stays] is meant to remain the server's state. If one of them moved the position, [stays]
     * is written back. If somebody else did, theirs remains and the next sync deals with it.
     */
    private fun reportAside(itemId: String, stays: ServerProgress?, sessions: List<ListenSession>) {
        if (sessions.isEmpty()) return
        report(itemId, sessions)
        if (stays == null) return
        val now = api.getProgress(itemId)
        if (now != null && abs(now.time - stays.time) > EPS_S && isOwn(itemId, now)) api.patchProgress(itemId, stays.time, stays.duration, stays.lastUpdate)
        store.clearSent(itemId)
    }

    private fun isOwn(itemId: String, server: ServerProgress) = store.sent(itemId).any { abs(it - server.time) <= EPS_S }

    /**
     * Has somebody else moved the server's position away from the shared state? Not if it is near the phone's or one of
     * our own writes. A server that merely noted something else about the book, such as a page of the e-book, has not
     * moved either, and without a shared state its beginning is no position worth asking about.
     */
    private fun isForeign(local: LocalProgress, server: ServerProgress): Boolean =
        abs(server.time - (local.baseTime ?: 0.0)) > NEAR_S && abs(server.time - local.time) > NEAR_S && !isOwn(local.itemId, server)

    /** Notes the question, once for each state of the server, and leaves everything else as it is. */
    private fun ask(local: LocalProgress, server: ServerProgress): List<SyncEvent> {
        val itemId = local.itemId
        if (store.conflict(itemId)?.let { abs(it.server.time - server.time) <= EPS_S } == true) return emptyList()
        store.addHistory(itemId, wall(), local.time, null, Note.PHONE_POSITION)
        store.addHistory(itemId, wall(), server.time, null, Note.SERVER_POSITION)
        store.saveConflict(Conflict(itemId, local.time, server))
        log("Two positions for ${name(itemId)}: ${TimeText.clock(local.time)} on the phone, ${TimeText.clock(server.time)} on the server. Waiting for an answer")
        return listOf(SyncEvent.Conflict(itemId, local.time, server))
    }

    private fun differsFromBase(local: LocalProgress, server: ServerProgress?): Boolean {
        if (server == null) return local.hasBase && (local.baseTime ?: 0.0) > NEAR_S
        if (!local.hasBase) return true
        return server.lastUpdate != local.baseLastUpdate || abs(server.time - (local.baseTime ?: 0.0)) > EPS_S
    }

    companion object {
        /** Differences of up to a second count as the same position. */
        const val NEAR_S = 1.0
        const val EPS_S = 0.5
        const val MIN_LISTENED_S = 1.0

        /** Sent sessions that are not closed are kept this long (see [Recorder.SESSION_GAP_MS]). */
        const val SESSION_KEEP_MS = 30 * 60_000L
    }
}
