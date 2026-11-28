package com.findmycat.app

import android.content.Context
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CloudSessionTest {
    private val server = MockWebServer()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var file: File
    private fun session() = CloudSession(SecureStore(file) { key }, allowLoopback = true)
    @Before fun start() {
        server.start()
        val context: Context = RuntimeEnvironment.getApplication()
        file = File(context.filesDir, "session-test")
        file.delete()
    }
    @After fun stop() { server.shutdown(); file.delete() }
    private fun reply(body: String, cookie: Boolean = false) {
        server.enqueue(MockResponse().setBody(body).apply {
            if (cookie) addHeader("Set-Cookie", "JSESSIONID=local-session; Path=/api; HttpOnly")
        })
    }
    private fun bootstrap() {
        reply("""[{"id":7,"name":"Milo","uniqueId":"000042","attributes":{"emoji":"🐈"}}]""")
        reply("""[{"id":9,"deviceId":7,"latitude":51.5,"longitude":-0.1,"valid":true}]""")
    }
    @Test fun loginAndRestartValidateBeforeAuthenticatedBootstrap() {
        val first = session()
        assertTrue(first.restore() is SessionState.Setup)
        assertTrue(first.configure(server.url("/").toString()) is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        reply("""{"id":3,"email":"cat+one@example.org"}""", cookie = true)
        bootstrap()
        val home = first.login("cat+one@example.org", "a &+=é") as SessionState.Home
        assertEquals("000042", home.devices.single().uniqueId)
        assertEquals(7L, home.positions.single().deviceId)
        val login = server.takeRequest()
        assertEquals("POST /api/session HTTP/1.1", login.requestLine)
        assertEquals("application/x-www-form-urlencoded", login.getHeader("Content-Type"))
        assertEquals("email=cat%2Bone%40example.org&password=a%20%26%2B%3D%C3%A9", login.body.readUtf8())
        assertEquals("/api/devices", server.takeRequest().path)
        assertEquals("JSESSIONID=local-session", server.takeRequest().getHeader("Cookie"))
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("local-session"))
        reply("""{"id":3,"email":"cat+one@example.org"}""")
        bootstrap()
        assertTrue(session().restore() is SessionState.Home)
        val validation = server.takeRequest()
        assertEquals("GET /api/session HTTP/1.1", validation.requestLine)
        assertEquals("JSESSIONID=local-session", validation.getHeader("Cookie"))
        assertEquals("/api/devices", server.takeRequest().path)
        assertEquals("/api/positions", server.takeRequest().path)
    }

    @Test fun incompleteAccountChangeCannotRestorePreviousAccount() {
        val active = session()
        active.configure(server.url("/").toString())
        reply("""{"id":3}""", cookie = true)
        bootstrap()
        assertTrue(active.login("first@example.org", "test") is SessionState.Home)
        repeat(3) { server.takeRequest() }
        assertTrue(active.login("second@example.org", "") is SessionState.Login)
        // If old credentials survive, this response would allow the old account to load.
        reply("""{"id":3}""")
        bootstrap()
        val restored = session().restore()
        assertTrue(restored is SessionState.Login)
        assertEquals("second@example.org", (restored as SessionState.Login).email)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    private fun signedIn(): CloudSession {
        val active = session()
        active.configure(server.url("/").toString())
        reply("""{"id":3}""", cookie = true)
        bootstrap()
        assertTrue(active.login("owner@example.org", "private-password") is SessionState.Home)
        val login = server.takeRequest()
        assertNull(login.getHeader("Cookie"))
        repeat(2) { assertEquals("JSESSIONID=local-session", server.takeRequest().getHeader("Cookie")) }
        return active
    }

    @Test fun productionSetupRejectsUnsafeEndpointsWithoutNetworkAccess() {
        val production = CloudSession(SecureStore(file) { key })
        assertTrue(production.restore() is SessionState.Setup)
        listOf("", "not an endpoint", "http://example.org", server.url("/").toString(),
            "https://user:pass@example.org", "https://@example.org", "https://example.org/#part",
            "https://example.org/#", "https://example.org/api", "https://example.org/?key=value").forEach {
            assertTrue(it, production.configure(it) is SessionState.Setup)
        }
        assertTrue(production.configure("https://cloud.example.org") is SessionState.Login)
        assertTrue(CloudSession(SecureStore(file) { key }).restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun encryptedPersistenceContainsNoPasswordAndDetectsTampering() {
        signedIn()
        val persisted = SecureStore(file) { key }.read()!!
        assertFalse(persisted.contains("private-password"))
        assertFalse(persisted.contains("password"))
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("owner@example.org"))
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val result = session().restore() as SessionState.Setup
        assertTrue(result.message!!.contains("Secure storage"))
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun expiredSavedSessionClearsCookiesAndPreservesEmail() {
        signedIn()
        server.enqueue(MockResponse().setResponseCode(401))
        val result = session().restore() as SessionState.Login
        assertEquals("owner@example.org", result.email)
        assertEquals("Your session expired. Sign in again.", result.message)
        assertEquals("/api/session", server.takeRequest().path)
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun savedAccountMismatchRequiresSignInAndNeverBootstraps() {
        signedIn()
        reply("""{"id":4}""")
        val result = session().restore() as SessionState.Login
        assertEquals("The saved account changed. Sign in again.", result.message)
        server.takeRequest()
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun changingOriginDoesNotTransferCookiesOrAccount() {
        val active = signedIn()
        val other = MockWebServer()
        other.start()
        try {
            assertTrue(active.configure(other.url("/").toString()) is SessionState.Login)
            val restored = session().restore() as SessionState.Login
            assertEquals("", restored.email)
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
            other.enqueue(MockResponse().setResponseCode(401))
            active.login("other@example.org", "test")
            assertNull(other.takeRequest().getHeader("Cookie"))
        } finally { other.shutdown() }
    }

    @Test fun crossOriginCredentialRedirectIsNotFollowed() {
        val other = MockWebServer()
        other.start()
        try {
            val active = session()
            active.configure(server.url("/").toString())
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", other.url("/api/session")))
            val result = active.login("owner@example.org", "private-password") as SessionState.Login
            assertTrue(result.message!!.contains("redirected"))
            assertEquals(1, server.requestCount)
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
            assertTrue(session().restore() is SessionState.Login)
        } finally { other.shutdown() }
    }

    @Test fun failedSignInAndMalformedSessionNeverLoadAccountData() {
        val active = session()
        active.configure(server.url("/").toString())
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue((active.login("owner@example.org", "test") as SessionState.Login).message!!.contains("Sign-in failed"))
        server.takeRequest()
        reply("not-json", cookie = true)
        assertTrue((active.login("owner@example.org", "test") as SessionState.Login).message!!.contains("invalid data"))
        server.takeRequest()
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun missingSessionCookieNeverBootstraps() {
        val active = session()
        active.configure(server.url("/").toString())
        reply("""{"id":3}""")
        val result = active.login("owner@example.org", "test") as SessionState.Login
        assertTrue(result.message!!.contains("session cookie"))
        server.takeRequest()
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun malformedValidationFailsClosedBeforeBootstrap() {
        signedIn()
        reply("""{"email":"no-id@example.org"}""")
        val result = session().restore() as SessionState.Login
        assertTrue(result.message!!.contains("invalid data"))
        assertEquals("/api/session", server.takeRequest().path)
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun unavailableValidationRetainsSessionForExplicitRetry() {
        signedIn()
        server.enqueue(MockResponse().setResponseCode(503))
        val failed = session().restore() as SessionState.Login
        assertTrue(failed.message!!.contains("HTTP 503"))
        server.takeRequest()
        reply("""{"id":3}""")
        bootstrap()
        assertTrue(session().restore() is SessionState.Home)
        assertEquals("JSESSIONID=local-session", server.takeRequest().getHeader("Cookie"))
        repeat(2) { server.takeRequest() }
    }

    @Test fun networkFailureIsVisibleAndDoesNotCreateHome() {
        val active = session()
        active.configure(server.url("/").toString())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val result = active.login("owner@example.org", "test") as SessionState.Login
        assertTrue(result.message!!.contains("Cannot reach"))
    }

    @Test fun malformedDeviceIdentityDoesNotBecomeANumericString() {
        val active = session()
        active.configure(server.url("/").toString())
        reply("""{"id":3}""", cookie = true)
        reply("""[{"id":7,"name":"Milo","uniqueId":42}]""")
        val result = active.login("owner@example.org", "test") as SessionState.Login
        assertTrue(result.message!!.contains("invalid data"))
        repeat(2) { server.takeRequest() }
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun missingSavedRecordCannotReuseAnInMemoryAccount() {
        val active = signedIn()
        assertTrue(file.delete())
        assertTrue(active.restore() is SessionState.Setup)
        reply("""{"id":3}""")
        bootstrap()
        assertTrue(active.refresh() is SessionState.Setup)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun failedNewAccountSignInCannotPreserveThePreviousHome() {
        val active = signedIn()
        server.enqueue(MockResponse().setResponseCode(503))
        val next = active.login("second@example.org", "test")
        assertTrue(next is SessionState.Login)
        assertEquals("second@example.org", (next as SessionState.Login).email)
        server.takeRequest()
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun cookieRevocationDuringValidationRequiresSignInWithoutBootstrap() {
        signedIn()
        server.enqueue(MockResponse().setBody("""{"id":3}""")
            .addHeader("Set-Cookie", "JSESSIONID=deleted; Path=/api; Max-Age=0"))
        // A successful response body does not override explicit cookie revocation.
        bootstrap()
        val result = session().restore()
        assertTrue(result is SessionState.Login)
        assertEquals("/api/session", server.takeRequest().path)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun malformedPositionsAndExpiredBootstrapDoNotShowPartialHome() {
        val active = session()
        active.configure(server.url("/").toString())
        reply("""{"id":3}""", cookie = true)
        reply("[]")
        reply("{broken")
        assertTrue((active.login("owner@example.org", "test") as SessionState.Login).message!!.contains("invalid data"))
        repeat(3) { server.takeRequest() }
        reply("""{"id":3}""", cookie = true)
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue((active.login("owner@example.org", "test") as SessionState.Login).message!!.contains("expired"))
        repeat(2) { server.takeRequest() }
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }
}
