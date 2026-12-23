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

    /** Both sides had something new. The phone wins, the server's position is kept in the history. */
    data class ConflictKept(
        override val itemId: String,
        val localTime: Double,
        val serverTime: Double,
        val serverAt: Long,
    ) : SyncEvent

    /** The server has another position, but the book is playing right now: nothing was changed. */
    data class Deferred(
        override val itemId: String,
        val localTime: Double,
        val serverTime: Double,
        val serverAt: Long,
    ) : SyncEvent
}

class SyncReport(val events: List<SyncEvent>, val failedItems: Int)

/**
 * Syncs positions between the phone and Audiobookshelf.
 *
 * Rules:
 * 1. If something was heard or moved on the phone since the last shared state, the phone wins. If the server had
 *    a different position by then, that one goes into the history.
 * 2. If the phone has nothing new and the server has another position, it is taken over, but never while the book
 *    is playing.
 * 3. Both sides are compared with the remembered shared state, not by their clocks. A wrong clock on either side
 *    therefore does not change the outcome.
 *
 * The phone's position is written with `PATCH /api/me/progress` and read back afterwards. It only counts as
 * synced once the server confirms it.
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
    private enum class Decision { PUSH, ADOPT, REBASE, DEFER, NONE }

    /**
     * Positions that went to the server without a confirmation coming back (connection lost). If listening goes on,
     * the server holds exactly such a position at the next sync: that is our own, not a conflict.
     */
    private val unconfirmed = HashMap<String, MutableList<Double>>()

    /** Books the server no longer knows, already noted in the log. */
    private val goneItems = ConcurrentHashMap.newKeySet<String>()

    /** Per book the foreign state last written to the history as a conflict, so that a retry does not add it again. */
    private val notedConflicts = HashMap<String, ServerProgress>()

    /** Conflict notices that are only shown once the phone's position is on the server. */
    private val openConflicts = HashMap<String, SyncEvent.ConflictKept>()

    /** Books missing on the server at the last sync. Their position stays pending, but retrying does not help. */
    val gone: Set<String> get() = goneItems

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
                val done = syncItem(id, server[id])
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
        unconfirmed -= itemId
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

    @Throws(IOException::class)
    fun syncItem(itemId: String, s0: ServerProgress?): List<SyncEvent> {
        val local = store.progress(itemId) ?: LocalProgress(itemId)
        val allSessions = store.sessions(itemId)
        val unsent = allSessions.filter { it.listened >= MIN_LISTENED_S && it.updatedAt > it.sentUpdatedAt }
        val serverDiffers = differsFromBase(local, s0)
        val serverTime = s0?.time ?: 0.0

        val decision = when {
            local.dirty -> Decision.PUSH
            s0 == null && !local.hasBase -> if (local.time > 0) Decision.PUSH else Decision.NONE
            !serverDiffers -> Decision.NONE
            abs(serverTime - local.time) <= NEAR_S && (s0?.finished ?: false) == local.finished -> Decision.REBASE
            isPlaying(itemId) -> Decision.DEFER
            else -> Decision.ADOPT
        }

        if (s0 == null && (decision == Decision.ADOPT || decision == Decision.DEFER)) {
            // No state left on the server: if only that was deleted, the phone follows. If the whole book is gone, the position stays
            if (!api.hasItem(itemId)) throw ApiException(404, "The book is no longer on the server")
            goneItems -= itemId
        }

        // A foreign state goes into the history before the first write replaces it on the server. It is only a
        // real conflict if it does not come from one of our own sessions or writes.
        val sentBefore = unconfirmed[itemId]?.toList().orEmpty()
        if (decision == Decision.PUSH && s0 != null && serverDiffers && abs(s0.time - local.time) > NEAR_S &&
            allSessions.none { abs(it.time - s0.time) <= NEAR_S } && sentBefore.none { abs(it - s0.time) <= EPS_S }
        ) {
            if (notedConflicts[itemId] != s0) {
                store.addHistory(itemId, wall(), s0.time, local.time, Note.SERVER_NOT_USED)
                notedConflicts[itemId] = s0
                log("Conflict for ${name(itemId)}: kept ${TimeText.clock(local.time)} from the phone, the server had ${TimeText.clock(s0.time)}")
            }
            openConflicts[itemId] = SyncEvent.ConflictKept(itemId, local.time, s0.time, s0.lastUpdate)
        }

        // Sessions first: the server may move the position to that of the session,
        // the step after this restores the decided state.
        var posted = false
        for (s in unsent) {
            if (api.postSession(s)) store.markSessionSent(s.id, s.updatedAt) else store.dropSession(s.id)
            posted = true
        }

        val events = ArrayList<SyncEvent>()
        when (decision) {
            Decision.PUSH -> {
                val duration = if (local.duration > 0) local.duration else (s0?.duration ?: 0.0)
                if (sentBefore.none { abs(it - local.time) <= EPS_S }) unconfirmed.getOrPut(itemId) { ArrayList() } += local.time
                api.patchProgress(itemId, local.time, duration, local.updatedAt)
                val confirmed = api.getProgress(itemId)
                    ?: throw ApiException(0, "The server returned no position after writing")
                if (abs(confirmed.time - local.time) > EPS_S) {
                    throw ApiException(0, "The server shows ${TimeText.clock(confirmed.time)} instead of ${TimeText.clock(local.time)}")
                }
                unconfirmed -= itemId
                goneItems -= itemId
                store.commitSynced(itemId, local.version, confirmed)
                notedConflicts -= itemId
                openConflicts.remove(itemId)?.let { events += it.copy(localTime = local.time) }
                events += SyncEvent.Pushed(itemId, local.time)
            }

            Decision.ADOPT -> {
                val target = restoreIfMoved(itemId, s0, posted) ?: ServerProgress(0.0, local.duration, 0, false)
                if (isPlaying(itemId)) {
                    // Playback started in the meantime: leave it alone
                    events += SyncEvent.Deferred(itemId, local.time, target.time, target.lastUpdate)
                } else if (store.adoptServer(itemId, local.version, target)) {
                    val initial = !local.hasBase && local.time == 0.0
                    if (!initial) {
                        store.addHistory(itemId, wall(), target.time, local.time, Note.FROM_SERVER)
                        log("Took over the server position of ${name(itemId)}: ${TimeText.clock(local.time)} to ${TimeText.clock(target.time)}")
                    }
                    events += SyncEvent.Adopted(itemId, local.time, target.time, target.lastUpdate, initial)
                }
            }

            Decision.REBASE -> {
                val target = restoreIfMoved(itemId, s0, posted)
                if (target != null) store.commitSynced(itemId, local.version, target)
            }

            Decision.DEFER -> {
                restoreIfMoved(itemId, s0, posted)
                events += SyncEvent.Deferred(itemId, local.time, serverTime, s0?.lastUpdate ?: 0)
            }

            Decision.NONE -> restoreIfMoved(itemId, s0, posted)
        }
        return events
    }

    /**
     * After reporting sessions: check whether the server moved its position although [s0] is meant to stay, and
     * write it back in that case.
     */
    private fun restoreIfMoved(itemId: String, s0: ServerProgress?, posted: Boolean): ServerProgress? {
        if (!posted || s0 == null) return s0
        val s1 = api.getProgress(itemId)
        if (s1 != null && abs(s1.time - s0.time) <= EPS_S && s1.lastUpdate == s0.lastUpdate) return s1
        api.patchProgress(itemId, s0.time, s0.duration, s0.lastUpdate)
        return api.getProgress(itemId) ?: s0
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
