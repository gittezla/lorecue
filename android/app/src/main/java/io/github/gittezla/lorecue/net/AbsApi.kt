package io.github.gittezla.lorecue.net

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.ListenSession
import io.github.gittezla.lorecue.core.ServerApi
import io.github.gittezla.lorecue.core.ServerProgress
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Where the tokens are kept. Encrypted on the phone, in memory in tests. */
interface TokenStore {
    fun load(): Tokens?
    fun save(tokens: Tokens?)
}

/** Why signing in did not work, apart from the connection. */
class SignInException(val problem: Problem) : IOException(problem.name) {
    enum class Problem { WRONG_PASSWORD, TOO_MANY_TRIES, OLD_SERVER, REFUSED }
}

/**
 * Access to Audiobookshelf. All calls block and belong on a background thread. Network failures come as
 * [IOException], error statuses as [ApiException], an expired sign-in as [AuthException].
 *
 * The password is only used for the one call of [login] and never stored or logged. After that the app works with
 * tokens (access for an hour, renewal for 30 days).
 */
class AbsApi(
    private val baseUrl: () -> String,
    private val tokens: TokenStore,
    private val device: () -> DeviceInfo,
    /** Address of the Lorecue server, empty without one. It gets the same access token. */
    private val loreUrl: () -> String = { "" },
    private val bookOf: (String) -> Book?,
) : ServerApi {

    private val refreshLock = Any()

    @Volatile
    private var cached: Tokens? = tokens.load()

    val loggedIn get() = cached != null
    val username get() = cached?.username.orEmpty()
    val userId get() = cached?.userId.orEmpty()

    /** Without a token: for signing in, renewing and checking the connection. */
    private val plain = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val ping = plain.newBuilder().callTimeout(PING_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()

    private val auth = Interceptor { chain ->
        val request = chain.request()
        val token = cached?.access
        if (token == null || !ours(request)) chain.proceed(request)
        else chain.proceed(request.newBuilder().header("Authorization", "Bearer $token").build())
    }

    /** On a 401 renew the token once and repeat the call. */
    private val reauth = object : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            if (!ours(response.request) || response.priorResponse != null) return null
            val used = response.request.header("Authorization")?.removePrefix("Bearer ")
            val fresh = synchronized(refreshLock) {
                val now = cached ?: return null
                // OkHttp rethrows anything but an IOException on its own thread, which would crash the app
                try {
                    if (now.access != used) now else refresh(now)
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException("Renewing the token failed (${e.javaClass.simpleName})", e)
                }
            }
            return response.request.newBuilder().header("Authorization", "Bearer ${fresh.access}").build()
        }
    }

    /** With a token, for the API. */
    val http: OkHttpClient = plain.newBuilder()
        .addInterceptor(auth)
        .authenticator(reauth)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    /** With a token, for audio and downloads: no limit for the whole call. */
    val media: OkHttpClient = http.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    /** Tokens only ever go to the two servers the user entered. */
    private fun ours(request: Request): Boolean {
        val url = request.url.toString()
        return listOf(baseUrl(), loreUrl()).any { it.isNotEmpty() && url.startsWith(it.trimEnd('/') + "/") }
    }

    private fun url(path: String) = baseUrl().trimEnd('/') + path

    // ---- Sign-in ----

    /** Can the server be reached? Answers after [PING_TIMEOUT_MS] at the latest. */
    fun ping(): Boolean = try {
        ping.newCall(Request.Builder().url(url("/ping")).build()).execute().use { it.isSuccessful && it.body.string().contains("success") }
    } catch (_: IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    /** Signs in at [address]. The caller stores the address once this worked. */
    @Throws(IOException::class)
    fun login(address: String, username: String, password: String) {
        val body = JSONObject().put("username", username).put("password", password).toString().toRequestBody(JSON)
        val request = Request.Builder().url(address.trimEnd('/') + "/login").header("x-return-tokens", "true").post(body).build()
        plain.newCall(request).execute().use { response ->
            when {
                response.code == 401 -> throw SignInException(SignInException.Problem.WRONG_PASSWORD)
                response.code == 429 -> throw SignInException(SignInException.Problem.TOO_MANY_TRIES)
                !response.isSuccessful -> throw SignInException(SignInException.Problem.REFUSED)
            }
            val fresh = runCatching { AbsJson.tokens(response.body.string()) }.getOrElse { throw SignInException(SignInException.Problem.OLD_SERVER) }
            synchronized(refreshLock) { store(fresh) }
        }
    }

    /** Signs out: ends the session on the server if it can be reached and deletes the tokens. */
    fun logout() {
        // Not in the middle of a renewal, it would store tokens again afterwards
        val old = synchronized(refreshLock) { cached.also { store(null) } }
        if (old != null) {
            runCatching {
                plain.newCall(Request.Builder().url(url("/logout")).header("x-refresh-token", old.refresh).post(EMPTY).build()).execute().close()
            }
        }
    }

    private fun refresh(old: Tokens): Tokens {
        val request = Request.Builder().url(url("/auth/refresh")).header("x-refresh-token", old.refresh).post(EMPTY).build()
        plain.newCall(request).execute().use { response ->
            if (response.code == 401) {
                // The renewal token expired or was revoked. The positions stay on the phone until the user signs in again
                store(null)
                throw AuthException("The sign-in has expired")
            }
            if (!response.isSuccessful) throw ApiException(response.code, "The server did not renew the token (status ${response.code})")
            return AbsJson.tokens(response.body.string(), old.refresh).also { store(it) }
        }
    }

    private fun store(t: Tokens?) {
        cached = t
        tokens.save(t)
    }

    // ---- Progress (ServerApi) ----

    override fun allProgress(): Map<String, ServerProgress> = AbsJson.allProgress(get("/api/me"))

    override fun hasItem(itemId: String): Boolean {
        val (code, body) = call(Request.Builder().url(url("/api/items/$itemId")).build())
        return when {
            code == 404 -> false
            code in 200..299 -> true
            else -> throw failure(code, body)
        }
    }

    override fun getProgress(itemId: String): ServerProgress? {
        val (code, body) = call(Request.Builder().url(url("/api/me/progress/$itemId")).build())
        return when {
            code == 404 -> null
            code in 200..299 -> AbsJson.progress(body)
            else -> throw failure(code, body)
        }
    }

    override fun patchProgress(itemId: String, time: Double, duration: Double, lastUpdate: Long) {
        val body = AbsJson.progressPatch(time, duration, lastUpdate).toRequestBody(JSON)
        val (code, text) = call(Request.Builder().url(url("/api/me/progress/$itemId")).patch(body).build())
        if (code !in 200..299) throw failure(code, text)
    }

    override fun postSession(session: ListenSession): Boolean {
        val userId = cached?.userId ?: throw AuthException("Not signed in")
        val body = AbsJson.session(session, bookOf(session.itemId), userId, device()).toRequestBody(JSON)
        val (code, text) = call(Request.Builder().url(url("/api/session/local")).post(body).build())
        return when {
            code in 200..299 -> true
            // The server no longer knows the book, so the session can never be filed
            code == 500 && (text.contains("Media item not found") || text.contains("Library not found")) -> false
            else -> throw failure(code, text)
        }
    }

    /** Listening time per day across all devices of the account (`GET /api/me/listening-stats`). */
    fun listeningDays(): Map<String, Double> = AbsJson.listeningDays(get("/api/me/listening-stats"))

    // ---- Library ----

    fun libraries(): List<Library> = AbsJson.libraries(get("/api/libraries"))

    fun items(libraryId: String): List<Book> = AbsJson.items(get("/api/libraries/$libraryId/items?limit=0&minified=1"))

    fun item(itemId: String): Book = AbsJson.item(get("/api/items/$itemId?expanded=1"))

    fun fileUrl(itemId: String, ino: String, server: String = baseUrl()) = server.trimEnd('/') + "/api/items/$itemId/file/$ino"

    fun coverUrl(itemId: String) = url("/api/items/$itemId/cover?width=600&format=jpeg")

    // ---- Helpers ----

    private fun get(path: String): String {
        val (code, body) = call(Request.Builder().url(url(path)).build())
        if (code !in 200..299) throw failure(code, body)
        return body
    }

    private fun call(request: Request): Pair<Int, String> {
        if (cached == null) throw AuthException("Not signed in")
        return http.newCall(request).execute().use { it.code to it.body.string() }
    }

    private fun failure(code: Int, body: String): ApiException =
        if (code == 401) AuthException("The sign-in has expired")
        else ApiException(code, "status $code, ${body.take(120).replace('\n', ' ')}")

    companion object {
        const val PING_TIMEOUT_MS = 2000L
        internal val JSON = "application/json; charset=utf-8".toMediaType()
        private val EMPTY: RequestBody = ByteArray(0).toRequestBody(null)
    }
}
