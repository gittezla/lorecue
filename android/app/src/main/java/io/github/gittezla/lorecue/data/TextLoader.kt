package io.github.gittezla.lorecue.data

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Fetches the texts of all books to the phone, one after the other. What is there already is skipped, so a run that was
 * cut short simply goes on the next time.
 *
 * [free] is the space left on the phone, [work] runs something in the background, [notify] calls on the main thread.
 */
class TextLoader(
    private val store: ReadStore,
    private val free: () -> Long,
    private val work: (() -> Unit) -> Unit,
    private val notify: (() -> Unit) -> Unit,
) {
    /** So many of the texts have been dealt with. A total of 0 means that the list is still being fetched. */
    data class Progress(val done: Int, val total: Int)

    enum class End {
        DONE,

        /** Single texts are still missing although the server answers. */
        INCOMPLETE,

        /** The server does not answer. */
        OFFLINE,
        NO_SPACE,
    }

    private class Job {
        @Volatile
        var stopped = false

        /** The texts are being removed from the phone, so the one on its way goes too. */
        @Volatile
        var discard = false
    }

    private var job: Job? = null

    /** null while nothing is being fetched. */
    @Volatile
    var progress: Progress? = null
        private set

    /** Called on the main thread with every step, and with the outcome at the end. After [stop] nothing comes any more. */
    val listeners = CopyOnWriteArrayList<(End?) -> Unit>()

    @Synchronized
    fun start() {
        if (job != null) return
        val mine = Job()
        job = mine
        progress = Progress(0, 0)
        work {
            val end = runCatching { run(mine) }.getOrDefault(End.INCOMPLETE)
            if (finish(mine)) tell(end)
        }
    }

    /** Stops after the text that is being fetched. With [discard] that one is not kept either. */
    @Synchronized
    fun stop(discard: Boolean = false) {
        val mine = job ?: return
        mine.discard = discard
        mine.stopped = true
        job = null
        progress = null
    }

    /** false if somebody stopped this run, and perhaps started another one. */
    @Synchronized
    private fun finish(mine: Job): Boolean {
        if (job !== mine) return false
        job = null
        progress = null
        return true
    }

    @Synchronized
    private fun step(mine: Job, now: Progress) {
        if (job !== mine) return
        progress = now
        tell(null)
    }

    private fun tell(end: End?) = notify { listeners.forEach { it(end) } }

    private fun run(mine: Job): End {
        if (free() < RESERVE) return End.NO_SPACE
        if (!store.refreshList()) return End.OFFLINE
        val missing = store.missing()
        step(mine, Progress(0, missing.size))
        for ((i, book) in missing.withIndex()) {
            val (entry, bytes) = book
            if (mine.stopped) return End.INCOMPLETE
            if (free() < bytes + RESERVE) return End.NO_SPACE
            val reached = store.prefetch(entry.key)
            if (mine.discard) store.drop(entry.key)
            if (!reached) return End.OFFLINE
            step(mine, Progress(i + 1, missing.size))
        }
        return if (store.missing().isEmpty()) End.DONE else End.INCOMPLETE
    }

    private companion object {
        /** This much stays free for everything else on the phone. */
        const val RESERVE = 50_000_000L
    }
}
