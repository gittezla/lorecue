package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.net.Address
import io.github.gittezla.lorecue.net.ServerProbe
import io.github.gittezla.lorecue.net.ServerProblem
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/** The address somebody types and what the app finds there. */
@RunWith(RobolectricTestRunner::class)
class AddressTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.close()

    @Test
    fun withoutASchemeHttpsComesFirst() {
        assertEquals(listOf("https://books.example.com", "http://books.example.com"), Address.candidates("  books.example.com/ "))
        assertEquals(listOf("https://192.0.2.7:13378", "http://192.0.2.7:13378"), Address.candidates("192.0.2.7:13378"))
        assertEquals(listOf("https://nas", "http://nas"), Address.candidates("nas"))
    }

    @Test
    fun aGivenSchemeIsKept() {
        assertEquals(listOf("http://nas:13378"), Address.candidates("http://nas:13378/"))
        assertEquals(listOf("https://example.com/audiobookshelf"), Address.candidates("HTTPS://example.com/audiobookshelf/?a=b#c"))
        assertEquals(listOf("http://[2001:db8::1]:8080"), Address.candidates("http://[2001:db8::1]:8080"))
    }

    @Test
    fun nonsenseIsNoAddress() {
        for (typed in listOf("", "   ", "ftp://example.com", "my books", "http://", "host:99999", "host:0", "user@host", "javascript:alert(1)", "-x")) assertEquals(typed, emptyList<String>(), Address.candidates(typed))
    }

    @Test
    fun knowsWhatIsEncrypted() {
        assertTrue(Address.encrypted("https://a"))
        assertFalse(Address.encrypted("http://a"))
        assertEquals("nas:13378", Address.short("http://nas:13378/"))
    }

    private fun url() = server.url("/").toString().trimEnd('/')
    private fun reply(body: String, code: Int = 200) = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    @Test
    fun findsBothServers() {
        server.start()
        reply("""{"success":true}""")
        assertEquals(url(), ServerProbe.audiobookshelf(url()).address)
        reply("""{"service":"lorecue","version":"0.1.0","api":1}""")
        assertEquals(url(), ServerProbe.lorecue(url()).address)
        assertEquals("/ping", server.takeRequest().url.encodedPath)
    }

    /** Typed without a scheme, on a server that only speaks http. */
    @Test
    fun fallsBackToHttpOnlyWhenThereIsNoEncryption() {
        // The attempt with https arrives as garbage, and how that ends differs from run to run
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body("""{"success":true}""").build()
        }
        server.start()
        assertEquals(url(), ServerProbe.audiobookshelf("${server.hostName}:${server.port}").address)
    }

    /** A certificate nobody vouches for ends the search. It must never turn into an unencrypted connection. */
    @Test
    fun aBadCertificateDoesNotLeadToHttp() {
        val own = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(own).build().sslSocketFactory())
        server.start()
        val check = ServerProbe.audiobookshelf("localhost:${server.port}")
        assertNull(check.address)
        assertEquals(ServerProblem.CERTIFICATE, check.problem)
        assertEquals("no request got through", 0, server.requestCount)
    }

    @Test
    fun anotherServiceIsNamedAsSuch() {
        server.start()
        for ((body, code) in listOf("<html>Router</html>" to 200, """{"service":"lorecue"}""" to 200, "{}" to 404, """{"success":false}""" to 200)) {
            reply(body, code)
            val check = ServerProbe.audiobookshelf(url())
            assertNull(body, check.address)
            assertEquals(body, ServerProblem.OTHER_SERVICE, check.problem)
        }
        reply("""{"success":true}""")
        assertEquals("an Audiobookshelf is no Lorecue server", ServerProblem.OTHER_SERVICE, ServerProbe.lorecue(url()).problem)
    }

    @Test
    fun aRedirectLeadsToTheFinalAddress() {
        server.start()
        server.enqueue(MockResponse.Builder().code(301).setHeader("Location", "/shelf/ping").build())
        reply("""{"success":true}""")
        assertEquals("${url()}/shelf", ServerProbe.audiobookshelf(url()).address)
    }

    @Test
    fun problemsAreToldApart() {
        assertEquals(ServerProblem.BAD_ADDRESS, ServerProbe.audiobookshelf("my books").problem)
        server.start()
        val address = url()
        server.close()
        assertEquals(ServerProblem.REFUSED, ServerProbe.audiobookshelf(address).problem)
        assertEquals(ServerProblem.UNKNOWN_HOST, ServerProbe.problem(UnknownHostException("x")))
        assertEquals(ServerProblem.TIMEOUT, ServerProbe.problem(SocketTimeoutException("x")))
        assertEquals(ServerProblem.TIMEOUT, ServerProbe.problem(ConnectException("Connection timed out")))
        assertEquals(ServerProblem.CERTIFICATE, ServerProbe.problem(SSLHandshakeException("Trust anchor for certification path not found.")))
        assertEquals(ServerProblem.NOT_ENCRYPTED, ServerProbe.problem(SSLException("Unable to parse TLS packet header")))
        assertEquals(ServerProblem.NOT_ENCRYPTED, ServerProbe.problem(SSLHandshakeException("connection closed")))
        assertEquals("closed because of the certificate", ServerProblem.CERTIFICATE, ServerProbe.problem(SSLHandshakeException("connection closed").apply { initCause(CertificateException("x")) }))
        assertEquals(ServerProblem.FAILED, ServerProbe.problem(IOException("x")))
        val both = ConnectException("Connection refused").apply { addSuppressed(SSLHandshakeException("Trust anchor for certification path not found.")) }
        assertEquals("refused at one address, a bad certificate at the other", ServerProblem.CERTIFICATE, ServerProbe.problem(both))
    }

    /** Before a password goes to another host than the typed one, the user has to agree. */
    @Test
    fun noticesAnotherHost() {
        assertTrue(Address.sameHost("books.example.com", "https://books.example.com"))
        assertTrue(Address.sameHost("http://Books.example.com:80/abs/", "https://books.example.com/abs"))
        assertTrue(Address.sameHost("192.0.2.10:13378", "http://192.0.2.10:13378"))
        assertFalse(Address.sameHost("books.example.com", "https://books.example.com.evil.example"))
        assertFalse(Address.sameHost("books.example.com", "https://evil.example/books.example.com"))
        assertFalse(Address.sameHost("example.com", "https://www.example.com"))
    }
}
