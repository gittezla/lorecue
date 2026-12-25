package io.github.gittezla.lorecue.net

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Access to the Lorecue server, which has the texts and the book knowledge. It accepts the access token of
 * Audiobookshelf, so there is no second sign-in. All calls block.
 */
class LoreApi(private val baseUrl: () -> String, private val abs: AbsApi) {

    val configured: Boolean get() = baseUrl().isNotEmpty()

    /**
     * For questions and paid reading: waits a long time for the answer and never asks a second time by itself. It has its
     * own calls, so that [AbsApi.cancel] before signing in does not end a question that costs money.
     */
    private val patient: OkHttpClient = abs.http.newBuilder()
        .dispatcher(Dispatcher())
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(200, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** The account is gone, and nobody waits for its answers any more. */
    fun cancel() = patient.dispatcher.cancelAll()

    /** The list of texts as JSON. */
    fun books(): String = text(abs.http, request("/v1/books"))

    /** A text as JSON. */
    fun book(key: String): ByteArray = bytes("/v1/books/$key/text")

    /** The knowledge about a book as JSON. */
    fun knowledge(key: String): ByteArray = bytes("/v1/books/$key/knowledge")

    /** An image of a text, as it is in the e-book. */
    fun image(key: String, index: Int): ByteArray = bytes("/v1/books/$key/images/$index")

    /** Sends a question about a book. [body] and the answer are JSON. */
    fun ask(key: String, body: String): String =
        text(patient, request("/v1/books/$key/ask").newBuilder().post(body.toRequestBody(AbsApi.JSON)).build())

    /** What it would cost to have the rest of a book read, as JSON. Only for an admin, like the two calls below. */
    fun estimate(key: String): String = text(patient, request("/v1/jobs/estimate?key=$key"))

    /** Has the rest of a book read, which costs money. It stops at [limit], in US dollars, or in tokens if no price is known. */
    fun makeSummaries(key: String, limit: Double, priced: Boolean) {
        val body = JSONObject().put("key", key).put(if (priced) "budget" else "budgetTokens", limit).toString()
        text(patient, request("/v1/jobs").newBuilder().post(body.toRequestBody(AbsApi.JSON)).build())
    }

    fun stopSummaries(job: String) {
        text(abs.http, request("/v1/jobs/$job").newBuilder().delete().build())
    }

    /** Which AI the server uses, as JSON. Only for an admin, like the calls below. */
    fun ai(): String = text(abs.http, request("/v1/ai"))

    /** Only what is named changes. */
    fun chooseAi(provider: String, model: String? = null, askModel: String? = null): String =
        text(abs.http, put("/v1/ai", JSONObject().put("provider", provider).putOpt("model", model).putOpt("askModel", askModel)))

    /** Hands an API key to the server. The app does not keep it. */
    fun saveAiKey(provider: String, key: String): String = text(patient, put("/v1/ai/key", JSONObject().put("provider", provider).put("key", key)))

    /** The models of a provider as JSON, with prices for the book [key], or for a usual novel if it is empty. */
    fun aiModels(provider: String, key: String): String = text(patient, request("/v1/ai/models?provider=$provider&key=$key"))

    /** The latest backup of the reading data as JSON, null if the server has none. */
    fun backup(): String? = try {
        text(abs.http, request("/v1/backup"))
    } catch (e: ApiException) {
        // A proxy says 404 too while the server restarts, and that is no answer
        if (e.code == 404 && e.reason == "not_found") null else throw e
    }

    fun sendBackup(body: String) {
        text(abs.http, request("/v1/backup").newBuilder().post(body.toRequestBody(AbsApi.JSON)).build())
    }

    private fun request(path: String): Request {
        val base = baseUrl().trimEnd('/')
        if (base.isEmpty()) throw ApiException(0, "No Lorecue server is set up")
        if (!abs.loggedIn) throw AuthException("Not signed in")
        return Request.Builder().url(base + path).build()
    }

    private fun put(path: String, body: JSONObject): Request = request(path).newBuilder().put(body.toString().toRequestBody(AbsApi.JSON)).build()

    private fun text(client: OkHttpClient, request: Request): String = client.newCall(request).execute().use { response ->
        val body = response.body.string()
        if (!response.isSuccessful) throw failure(response.code, body)
        body
    }

    private fun bytes(path: String): ByteArray = abs.media.newCall(request(path)).execute().use { response ->
        if (!response.isSuccessful) throw failure(response.code, response.body.string())
        response.body.bytes()
    }

    private fun failure(code: Int, body: String): ApiException {
        val o = runCatching { JSONObject(body) }.getOrNull()
        if (code == 401) return AuthException("The sign-in has expired")
        return ApiException(code, o?.optString("message").orEmpty().ifBlank { "status $code" }, o?.optString("error").orEmpty())
    }
}
