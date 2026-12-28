package io.github.gittezla.lorecue.sync

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.core.SyncEngine
import io.github.gittezla.lorecue.core.SyncEvent
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.data.Db
import io.github.gittezla.lorecue.net.AbsApi
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** What started a sync. [text] is for the log. */
enum class SyncReason(val text: String) {
    OPENED("app opened"), SIGNED_IN("signed in"), MANUAL("asked for"), PLAY("play"), PLAYING("playing"), PAUSED("paused"), SEEK("moved"),
    CLOSED("player closed"), CAR("car"), RETRY("retry"), ANSWERED("question answered"), NETWORK("network changed"), BACKGROUND("background"), SIGN_OUT("signing out"),
}

/** Something the user should know about a position, in words. */
data class Notice(val itemId: String, val title: String, val text: String)

/**
 * Starts syncing and repeats it quietly until everything is on the server: when the app opens, on pause, every
 * minute during playback, when the network changes, and every 15 minutes in the background while something is
 * pending. There is no error dialog, only the status line.
 */
class SyncRunner(
    private val context: Context,
    private val db: Db,
    private val api: AbsApi,
    private val engine: SyncEngine,
    private val log: (String) -> Unit,
    /** Does the data on the phone belong to the account that is signed in? One account's positions would end up in the other otherwise. */
    private val sameAccount: () -> Boolean = { true },
    /** Runs after every successful sync, for example to refresh the statistics. Failures in there do not matter to the sync. */
    private val afterSync: () -> Unit = {},
) {
    enum class State { NEVER, RUNNING, OK, WAITING, LOGIN, PARTIAL }

    data class Status(val state: State, val pending: Int, val lastOkAt: Long)

    @Volatile
    var status = Status(State.NEVER, 0, 0)
        private set

    /** Notices the user should see until they are dismissed. Only touch on the main thread. */
    val notices = ArrayList<SyncEvent>()

    /** Is a screen of the app in the foreground? Otherwise notices come as notifications. */
    @Volatile
    var uiVisible = false

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lorecue-sync") }
    private val main = Handler(Looper.getMainLooper())
    private val statusListeners = CopyOnWriteArraySet<() -> Unit>()
    private val eventListeners = CopyOnWriteArraySet<(SyncEvent) -> Unit>()
    private val queued = AtomicBoolean(false)
    private val lastItemCheck = HashMap<String, Long>()

    @Volatile
    private var lastFailAt = 0L

    @Volatile
    private var networkChangedAt = 0L

    private val retry = Runnable { request(SyncReason.RETRY) }
    private val afterNetworkChange = Runnable { request(SyncReason.NETWORK) }

    fun start() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            // Android also reports every change of signal strength. Only another network, another kind of connection
            // (such as a VPN) or another address should count
            private var kind = ""
            private var addresses = ""
            override fun onAvailable(network: Network) = networkChanged()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val now = networkKind(network, caps)
                if (now != kind) {
                    kind = now
                    networkChanged()
                }
            }
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                val now = "$network " + link.linkAddresses.map { it.toString() }.sorted()
                if (now != addresses) {
                    addresses = now
                    networkChanged()
                }
            }
        })
        io.execute { publish(status.state, pendingCount()) }
    }

    private fun networkChanged() {
        networkChangedAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(afterNetworkChange)
        main.postDelayed(afterNetworkChange, 1500)
    }

    fun addStatusListener(l: () -> Unit) = statusListeners.add(l)
    fun removeStatusListener(l: () -> Unit) = statusListeners.remove(l)
    fun addEventListener(l: (SyncEvent) -> Unit) = eventListeners.add(l)
    fun removeEventListener(l: (SyncEvent) -> Unit) = eventListeners.remove(l)

    /** Starts a sync in the background. Several requests in a row become one run. */
    fun request(reason: SyncReason) {
        if (queued.compareAndSet(false, true)) {
            io.execute {
                queued.set(false)
                run(reason)
            }
        }
    }

    /**
     * Runs [work] while no sync is running. Blocks. For signing in and for deleting. A sync in the middle of that would
     * mix two accounts.
     */
    fun <T> alone(work: () -> T): T = try {
        io.submit(Callable(work)).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    /** The account changed. Notices of the old one go, and whoever shows the state of the sync hears about it. */
    fun accountChanged() {
        main.post {
            notices.clear()
            lastItemCheck.clear()
            // Notifications name books of the old account
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.activeNotifications.filter { it.notification.channelId == CHANNEL }.forEach { nm.cancel(it.id) }
            }
        }
        lastFailAt = 0
        io.execute {
            status = Status(State.NEVER, 0, 0)
            publish(State.NEVER, pendingCount())
        }
    }

    /** Syncs and waits for the end, but not longer than [maxSeconds]. Blocks. */
    fun runAndWait(reason: SyncReason, maxSeconds: Long = 180) {
        io.submit { run(reason) }.get(maxSeconds, TimeUnit.SECONDS)
    }

    /**
     * Right before playing: syncs this one book, so that a position set on another device arrives while nothing is
     * playing yet. [done] runs on the main thread once that is finished, or at once if the server is known to be out
     * of reach or was asked a moment ago.
     */
    fun checkBeforePlay(itemId: String, done: () -> Unit) {
        // This clock never jumps. If somebody set the time back, there would be no check for hours otherwise
        val now = SystemClock.elapsedRealtime()
        val fresh = lastItemCheck[itemId]?.let { now - it < 30_000 } == true
        val knownOffline = lastFailAt > 0 && lastFailAt > networkChangedAt && now - lastFailAt < 60_000
        if (!api.loggedIn || !sameAccount() || fresh || knownOffline || !hasNetwork()) {
            done()
            if (!fresh) request(SyncReason.PLAY)
            return
        }
        io.execute {
            try {
                if (!sameAccount()) {
                    // Somebody else signed in while this was waiting
                } else if (api.ping()) {
                    deliver(engine.syncItem(itemId))
                    main.post { lastItemCheck[itemId] = SystemClock.elapsedRealtime() }
                    publish(status.state, pendingCount())
                } else {
                    failed(State.WAITING)
                }
            } catch (_: AuthException) {
                failed(State.LOGIN)
            } catch (e: ApiException) {
                // The server is there, only this book failed. Other books are still checked before playing
                log("Sync before playing failed with ${e.message}")
            } catch (_: IOException) {
                failed(State.WAITING)
            } catch (e: Exception) {
                log("Sync before playing failed with ${e.message}")
            }
            main.post(done)
        }
    }

    private fun run(reason: SyncReason) {
        main.removeCallbacks(retry)
        if (!api.loggedIn || !sameAccount()) {
            publish(if (pendingCount() > 0 || status.state == State.LOGIN) State.LOGIN else State.NEVER, pendingCount())
            return
        }
        if (!hasNetwork()) {
            failed(State.WAITING)
            return
        }
        val before = status.state
        publish(State.RUNNING, status.pending)
        try {
            if (!api.ping()) {
                if (before != State.WAITING) log("Server out of reach (${reason.text}), sync is waiting")
                failed(State.WAITING)
                return
            }
            val report = engine.syncAll(::deliver)
            val pushed = report.events.count { it is SyncEvent.Pushed }
            if (worthLogging(reason, before, pushed, report.failedItems)) {
                val written = if (pushed == 1) "1 position written" else "$pushed positions written"
                log("Synced (${reason.text}), $written" + if (report.failedItems > 0) ", ${report.failedItems} failed" else "")
            }
            lastFailAt = 0
            status = Status(if (report.failedItems > 0) State.PARTIAL else State.OK, pendingCount(), System.currentTimeMillis())
            afterRun()
            runCatching { afterSync() }
        } catch (_: AuthException) {
            if (before != State.LOGIN) log("The sign-in has expired. Positions stay on the phone.")
            failed(State.LOGIN)
        } catch (e: IOException) {
            if (before != State.WAITING) log("Sync interrupted (${reason.text}), ${e.message}")
            failed(State.WAITING)
        } catch (e: Exception) {
            log("Sync failed (${reason.text}), $e")
            failed(State.PARTIAL)
        }
    }

    private fun pendingCount(): Int = runCatching { openItems() }.getOrDefault(status.pending)

    /**
     * Books still waiting for the server, fresh from the database. [status] can be a minute old during playback. Those
     * deleted on the server do not count, or the background work would never end.
     */
    fun openItems(): Int = (db.pendingItems() - engine.gone).size

    /** Is there anything another try could send? A book that waits for the user's answer does not count. */
    private fun retryHelps(): Boolean =
        runCatching { (db.pendingItems() - engine.gone - db.conflicts().map { it.itemId }.toSet()).isNotEmpty() }.getOrDefault(true)

    private fun failed(state: State) {
        lastFailAt = SystemClock.elapsedRealtime()
        publish(state, pendingCount())
    }

    private fun publish(state: State, pending: Int) {
        status = Status(state, pending, status.lastOkAt)
        afterRun()
    }

    private fun afterRun() {
        val s = status
        val more = s.pending > 0 && retryHelps()
        SyncWorker.ensure(context, more && s.state != State.LOGIN)
        main.removeCallbacks(retry)
        if (more && (s.state == State.WAITING || s.state == State.PARTIAL)) main.postDelayed(retry, RETRY_MS)
        main.post {
            showConflicts()
            statusListeners.forEach { it() }
        }
    }

    /** Open questions are on the phone, so they are back after a restart, and gone once they are settled. */
    private fun showConflicts() {
        val open = runCatching { db.conflicts() }.getOrNull() ?: return
        notices.removeAll { n -> n is SyncEvent.Conflict && open.none { it.itemId == n.itemId && it.server == n.server } }
        for (c in open) if (notices.none { it is SyncEvent.Conflict && it.itemId == c.itemId }) notices += SyncEvent.Conflict(c.itemId, c.phoneTime, c.server)
    }

    /** The answer to a conflict: go on with the phone's position. false with a full storage, the question stays open then. Main thread. */
    fun keepPhone(e: SyncEvent.Conflict): Boolean {
        if (!settle(e.itemId, e.server)) return false
        notices.remove(e)
        request(SyncReason.ANSWERED)
        return true
    }

    /**
     * The answer to a conflict or a hint: go on at the server's position. [move] sets it on the phone and says whether
     * that worked. false if [move] worked but the answer could not be stored, null if [move] did not work. Main thread.
     */
    fun takeServer(itemId: String, server: ServerProgress, move: () -> Boolean): Boolean? {
        // Move first. A sync in between would send the old position otherwise
        if (!move()) return null
        return settle(itemId, server).also { if (it) request(SyncReason.ANSWERED) }
    }

    private fun settle(itemId: String, server: ServerProgress) = runCatching { engine.settle(itemId, server) }
        .onFailure { log("The answer could not be stored (${it.javaClass.simpleName})") }.isSuccess

    private fun deliver(events: List<SyncEvent>) {
        if (events.isEmpty()) return
        main.post {
            for (e in events) {
                val show = when (e) {
                    is SyncEvent.Adopted -> !e.initial
                    is SyncEvent.Conflict, is SyncEvent.Deferred -> true
                    is SyncEvent.Pushed -> false
                }
                if (show) {
                    notices.removeAll { it.itemId == e.itemId }
                    notices += e
                    if (!uiVisible && e !is SyncEvent.Deferred) notify(e)
                }
                eventListeners.forEach { it(e) }
            }
        }
    }

    /** A notice in words, for the banner and the notification. */
    fun describe(e: SyncEvent): Notice {
        val text = when (e) {
            is SyncEvent.Adopted -> context.getString(R.string.notice_adopted, TimeText.clock(e.to), TimeText.clock(e.from))
            is SyncEvent.Conflict ->
                context.getString(R.string.notice_conflict, TimeText.clock(db.progress(e.itemId)?.time ?: e.localTime), TimeText.clock(e.server.time))
            is SyncEvent.Deferred -> context.getString(R.string.notice_deferred, TimeText.clock(e.server.time))
            is SyncEvent.Pushed -> ""
        }
        return Notice(e.itemId, db.book(e.itemId)?.title ?: context.getString(R.string.audiobook), text)
    }

    private fun notify(e: SyncEvent) {
        val notice = describe(e)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_notices), NotificationManager.IMPORTANCE_DEFAULT))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val open = launch?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(e.itemId.hashCode(), n) }
    }

    private fun hasNetwork(): Boolean = context.getSystemService(ConnectivityManager::class.java).activeNetwork != null

    private companion object {
        const val RETRY_MS = 2 * 60_000L
        const val CHANNEL = "notices"
    }
}

/** Network, kind of connection and whether it leads to the internet, without anything that changes all the time. */
@SuppressLint("InlinedApi") // Older versions answer false for kinds they do not know
internal fun networkKind(network: Network, caps: NetworkCapabilities): String {
    val transports = (0..NetworkCapabilities.TRANSPORT_USB).filter { caps.hasTransport(it) }
    return "$network $transports ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
}

/**
 * Does a successful sync go into the log? Not the usual one while listening (one position every minute), it would
 * fill the log within an hour. Only what stands out: the server is back, something failed, or positions were
 * caught up on in the background or for several books.
 */
internal fun worthLogging(reason: SyncReason, before: SyncRunner.State, pushed: Int, failed: Int): Boolean = when {
    failed > 0 -> true
    before == SyncRunner.State.WAITING || before == SyncRunner.State.LOGIN || before == SyncRunner.State.PARTIAL -> true
    pushed == 0 -> false
    pushed > 1 -> true
    else -> reason in setOf(SyncReason.BACKGROUND, SyncReason.NETWORK, SyncReason.RETRY)
}

/** Catches up on pending progress even when the app is closed. Only scheduled while something is pending. */
class SyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        runCatching { Lorecue.get(applicationContext).sync.runAndWait(SyncReason.BACKGROUND) }
        return Result.success()
    }

    companion object {
        private const val NAME = "sync"

        @Volatile
        private var scheduled: Boolean? = null

        fun ensure(context: Context, wanted: Boolean) {
            if (scheduled == wanted) return
            scheduled = wanted
            val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
            if (wanted) {
                val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
                wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
            } else {
                wm.cancelUniqueWork(NAME)
            }
        }
    }
}
