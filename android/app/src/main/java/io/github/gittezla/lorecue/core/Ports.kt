package io.github.gittezla.lorecue.core

import java.io.IOException

/**
 * The server answered with an error status. Not used for network failures. [reason] is the error code of the
 * Lorecue server ("no_ai_key"), empty for Audiobookshelf.
 */
open class ApiException(val code: Int, message: String, val reason: String = "") : IOException(message)

/** The sign-in expired or was revoked: the user has to sign in again. */
class AuthException(message: String) : ApiException(401, message)

/** What syncing needs from the storage on the phone. Every call is complete in itself (one transaction). */
interface ProgressStore {
    fun progress(itemId: String): LocalProgress?
    fun allProgress(): List<LocalProgress>

    /**
     * The position changed on the phone (by listening or seeking): store it, mark it as changed and count the
     * version up. [session] is stored in the same transaction.
     */
    fun record(itemId: String, time: Double, duration: Double, at: Long, session: ListenSession? = null)

    fun saveSession(session: ListenSession)

    /** All sessions of a book still on the phone, including those already sent. */
    fun sessions(itemId: String): List<ListenSession>

    fun itemsWithUnsentSessions(): Set<String>
    fun markSessionSent(id: String, sentUpdatedAt: Long)
    fun dropSession(id: String)

    /** Deletes sent sessions that are closed or older than [olderThan], only for books without pending changes. */
    fun cleanSessions(olderThan: Long)

    /**
     * The server now has [server], and that is our state: remember it as the shared state. The "changed" mark is
     * only removed if nothing was added since [expectVersion]. Ends a conflict and forgets [sent].
     */
    fun commitSynced(itemId: String, expectVersion: Long, server: ServerProgress): Boolean

    /**
     * Take over the server's state. Only works if nothing was added since [expectVersion] and nothing is waiting
     * to be sent; otherwise everything stays as it is. Ends a conflict and forgets [sent].
     * With [noteAt] the position so far goes into the history in the same transaction, so it is never replaced without a trace.
     */
    fun adoptServer(itemId: String, expectVersion: Long, server: ServerProgress, noteAt: Long? = null): Boolean

    /** The open question about a book, null if there is none. */
    fun conflict(itemId: String): Conflict?
    fun conflicts(): List<Conflict>
    fun saveConflict(conflict: Conflict)
    fun dropConflict(itemId: String)

    /** The user has seen [server] and decided: it becomes the shared state, position and "changed" mark stay. Ends the conflict. */
    fun settle(itemId: String, server: ServerProgress)

    /** Positions on their way to the server without a confirmation so far. If one of them is there, it is our own. */
    fun sent(itemId: String): List<Double>
    fun addSent(itemId: String, time: Double)
    fun clearSent(itemId: String)

    fun addHistory(itemId: String, at: Long, time: Double, fromTime: Double?, note: Note)

    /** Adds listening time to a day ("2026-12-07") for the statistics on the phone. */
    fun addHeard(day: String, seconds: Double)
}

/** What syncing needs from the server. Network failures are [IOException], error statuses [ApiException]. */
interface ServerApi {
    /** The positions of all audiobooks of this account (`GET /api/me`). */
    fun allProgress(): Map<String, ServerProgress>

    /** Does the server still have this book? */
    fun hasItem(itemId: String): Boolean

    /** The position of one book, null if the server has none. */
    fun getProgress(itemId: String): ServerProgress?

    /** Writes a position (`PATCH /api/me/progress/<id>`). Always wins, [lastUpdate] becomes its timestamp. */
    fun patchProgress(itemId: String, time: Double, duration: Double, lastUpdate: Long)

    /** Reports a listening session (`POST /api/session/local`). false: the server no longer knows the book. */
    fun postSession(session: ListenSession): Boolean
}
