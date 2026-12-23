package io.github.gittezla.lorecue.net

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/** Why a server cannot be used. The screens have a sentence for each. */
enum class ServerProblem {
    BAD_ADDRESS,
    UNKNOWN_HOST,
    REFUSED,
    TIMEOUT,

    /** The certificate is not valid or not trusted. There is no way around this in the app. */
    CERTIFICATE,

    /** https was used, but the server does not speak it. */
    NOT_ENCRYPTED,

    /** Something answers there, but it is another service. */
    OTHER_SERVICE,
    FAILED,
}

/** The result of looking at an address: the address to use, or the problem. */
class ServerCheck(val address: String?, val problem: ServerProblem? = null)

/** Finds out what answers at an address before a password is sent there. */
object ServerProbe {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Is there an Audiobookshelf at the typed address? Blocks. */
    fun audiobookshelf(typed: String): ServerCheck = first(typed, "/ping") { body -> runCatching { JSONObject(body).optBoolean("success") }.getOrDefault(false) }

    /** Is there a Lorecue server at the typed address? Blocks. */
    fun lorecue(typed: String): ServerCheck = first(typed, "/ping") { body -> runCatching { JSONObject(body).optString("service") == "lorecue" }.getOrDefault(false) }

    private fun first(typed: String, path: String, known: (String) -> Boolean): ServerCheck {
        val addresses = Address.candidates(typed)
        if (addresses.isEmpty()) return ServerCheck(null, ServerProblem.BAD_ADDRESS)
        var problem: ServerProblem? = null
        for (address in addresses) {
            val check = look(address, path, known)
            if (check.address != null) return check
            // A bad certificate must not lead to the same server without encryption
            if (check.problem == ServerProblem.CERTIFICATE) return check
            if (problem == null || problem == ServerProblem.NOT_ENCRYPTED || check.problem == ServerProblem.OTHER_SERVICE) problem = check.problem
        }
        return ServerCheck(null, problem)
    }

    private fun look(address: String, path: String, known: (String) -> Boolean): ServerCheck = try {
        client.newCall(Request.Builder().url(address + path).build()).execute().use { response ->
            val body = response.peekBody(PEEK).string()
            // After a redirect, for example from http to https, the final address counts
            val final = response.request.url.toString().removeSuffix(path)
            if (response.isSuccessful && known(body)) ServerCheck(final) else ServerCheck(null, ServerProblem.OTHER_SERVICE)
        }
    } catch (e: IOException) {
        ServerCheck(null, problem(e))
    } catch (_: IllegalArgumentException) {
        ServerCheck(null, ServerProblem.BAD_ADDRESS)
    }

    /**
     * What went wrong, in one word. A name can lead to several addresses, IPv4 and IPv6 for example. OkHttp reports
     * the first failure and attaches the others, and a bad certificate at one of them is what counts.
     */
    fun problem(e: IOException): ServerProblem {
        val all = (listOf(e) + e.suppressed.filterIsInstance<IOException>()).map(::single)
        return if (ServerProblem.CERTIFICATE in all) ServerProblem.CERTIFICATE else all.first()
    }

    private fun single(e: IOException): ServerProblem = when {
        e is UnknownHostException -> ServerProblem.UNKNOWN_HOST
        e is SocketTimeoutException || e.message == "timeout" -> ServerProblem.TIMEOUT
        e is ConnectException -> if (e.message.orEmpty().contains("timed out", ignoreCase = true)) ServerProblem.TIMEOUT else ServerProblem.REFUSED
        e is SSLException && !aboutCertificate(e) && (plainAnswer(e) || hungUp(e)) -> ServerProblem.NOT_ENCRYPTED
        e is SSLException -> ServerProblem.CERTIFICATE
        else -> ServerProblem.FAILED
    }

    /** The server answered an encrypted greeting with something else, usually plain http. */
    private fun plainAnswer(e: SSLException): Boolean {
        val text = e.message.orEmpty().lowercase()
        return "plaintext" in text || "wrong_version" in text || "wrong version" in text || "unable to parse tls" in text || "unsupported or unrecognized" in text
    }

    /** Some servers without encryption just close the connection when they are greeted that way. */
    private fun hungUp(e: SSLException): Boolean {
        val text = e.message.orEmpty().lowercase()
        return "closed" in text || "terminated" in text || "reset" in text || "eof" in text
    }

    private fun aboutCertificate(e: SSLException): Boolean = e is SSLPeerUnverifiedException || generateSequence<Throwable>(e) { it.cause }.take(8).any { it is CertificateException }

    private const val PEEK = 4096L
}
