package com.findmycat.app

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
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
class RemoteCommandsTest {
    private val server = MockWebServer()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var file: File
    private fun commands(loopback: Boolean = true) = RemoteCommands(SecureStore(file) { key }, loopback)
    private fun configured(): RemoteCommands = commands().apply {
        configure(RemoteCommands.Config(server.url("/").toString(), "73", "local-only-key"))
    }
    @Before fun start() {
        server.start()
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        file = File(context.filesDir, "remote-test")
        file.delete()
    }
    @After fun stop() { server.shutdown(); file.delete() }
    private fun lookup() {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[{"id":314,"name":"000042"}]}"""))
    }
    private fun accepted() {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
    }

    @Test fun pingUsesBackendStringIdentityAndExactHologramContract() {
        val commands = configured()
        lookup(); accepted()
        assertEquals("Ping request accepted. Tracker receipt is not confirmed.", commands.send("000042", "ping"))
        val lookup = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET /api/1/devices/?name=000042&orgid=73 HTTP/1.1", lookup.requestLine)
        assertEquals("Basic YXBpa2V5OmxvY2FsLW9ubHkta2V5", lookup.getHeader("Authorization"))
        assertNull(lookup.getHeader("Cookie"))
        val post = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST /api/1/devices/messages HTTP/1.1", post.requestLine)
        assertEquals("Basic YXBpa2V5OmxvY2FsLW9ubHkta2V5", post.getHeader("Authorization"))
        assertEquals("application/json; charset=utf-8", post.getHeader("Content-Type"))
        val body = JSONObject(post.body.readUtf8())
        assertEquals(setOf("deviceids", "data", "port", "protocol"), body.keys().asSequence().toSet())
        assertEquals(314, body.getJSONArray("deviceids").getInt(0))
        assertEquals(1, body.getJSONArray("deviceids").length())
        assertEquals("ping", body.get("data"))
        assertEquals("12345", body.get("port"))
        assertEquals("UDP", body.get("protocol"))
        assertNull(post.getHeader("Cookie"))
    }

    @Test fun restartRestoresEncryptedSettingsAndLostModeWithoutExposingTheKey() {
        val first = configured()
        assertTrue(first.configured())
        assertFalse(first.configuration().toString().contains("local-only-key"))
        assertFalse(RemoteCommands.Config(orgId = "73", apiKey = "local-only-key").toString().contains("local-only-key"))
        val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("local-only-key"))
        assertFalse(bytes.contains("127.0.0.1"))
        val restarted = commands()
        assertTrue(restarted.configured())
        assertEquals("73", restarted.configuration().orgId)
        assertTrue(restarted.configuration().hasApiKey)
        lookup(); accepted()
        assertEquals("Lost request accepted. Tracker receipt is not confirmed.", restarted.send("000042", "lost"))
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Cookie"))
        assertEquals("lost", JSONObject(server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()).get("data"))
    }

    @Test fun missingConfigurationAndInvalidModesNeverSendARequest() {
        val empty = commands()
        assertFalse(empty.configured())
        assertFalse(empty.configuration().hasApiKey)
        assertTrue(empty.send("000042", "ping").contains("not configured"))
        val active = configured()
        listOf("", "PING", "sound", "lost ").forEach {
            assertEquals("Choose Ping or Lost. No request was sent.", active.send("000042", it))
        }
        listOf("", "   ", "000042\n").forEach {
            assertTrue(active.send(it, "ping").contains("valid backend unique ID"))
        }
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun setupRejectsUnsafeOriginsAndOnlyExplicitTestsAllowHttpLoopback() {
        val production = commands(loopback = false)
        val unsafe = listOf("", "example.org", "http://example.org", server.url("/").toString(),
            "https://user:pass@example.org", "https://@example.org", "https://example.org/#",
            "https://example.org/?", "https://example.org/api", "https://example.org/a/..",
            "https://example.org/%2e", "https://example.org\\evil", "https://example.org:65536")
        unsafe.forEach { origin ->
            assertThrows(IllegalArgumentException::class.java) {
                production.configure(RemoteCommands.Config(origin, "73", "local-only-key"))
            }
            assertFalse(production.configured())
        }
        production.configure(RemoteCommands.Config(orgId = "73", apiKey = "local-only-key"))
        assertEquals("https://dashboard.hologram.io/", production.configuration().host)
        assertTrue(commands(loopback = false).configured())
        val testing = commands()
        listOf("http://example.org", "http://127.0.0.2", "http://localhost.evil.example").forEach { origin ->
            assertThrows(IllegalArgumentException::class.java) {
                testing.configure(RemoteCommands.Config(origin, "73", "local-only-key"))
            }
        }
        testing.configure(RemoteCommands.Config(server.url("/").toString(), "73", "local-only-key"))
        // A release-mode reader must not restore a test-only insecure endpoint.
        assertFalse(commands(loopback = false).configured())
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun blankKeyKeepsOnlyTheSameServiceOriginAndOrganization() {
        val active = configured()
        active.configure(RemoteCommands.Config(server.url("/").toString(), "73", ""))
        lookup(); accepted()
        active.send("000042", "ping")
        assertEquals("Basic YXBpa2V5OmxvY2FsLW9ubHkta2V5", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        server.takeRequest(1, TimeUnit.SECONDS)
        assertThrows(IllegalArgumentException::class.java) {
            active.configure(RemoteCommands.Config(server.url("/").toString(), "74", ""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            active.configure(RemoteCommands.Config("https://other.example.org", "73", ""))
        }
        assertEquals("73", active.configuration().orgId)
        assertEquals(server.url("/").toString(), commands().configuration().host)
    }

    @Test fun invalidOrganizationAndKeysNeverReplaceSavedConfiguration() {
        val active = configured()
        listOf("", "0", "-1", "73&other=74", " 73", "73.0").forEach { org ->
            assertThrows(IllegalArgumentException::class.java) {
                active.configure(RemoteCommands.Config(server.url("/").toString(), org, "replacement-key"))
            }
        }
        listOf("space key", "key\nheader", "key\u0000tail").forEach { value ->
            val failure = assertThrows(IllegalArgumentException::class.java) {
                active.configure(RemoteCommands.Config(server.url("/").toString(), "73", value))
            }
            assertFalse(failure.message!!.contains(value))
        }
        assertTrue(commands().configured())
        assertEquals("73", commands().configuration().orgId)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun aDifferentAccountStoreDoesNotInheritConfiguration() {
        configured()
        val other = File(file.parentFile, "remote-other-backend-account")
        other.delete()
        try {
            val separate = RemoteCommands(SecureStore(other) { key }, allowLoopback = true)
            assertFalse(separate.configured())
            assertTrue(separate.send("000042", "lost").contains("not configured"))
            assertTrue(commands().configured())
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        } finally { other.delete() }
    }

    @Test fun tamperedOrMalformedSecureSettingsFailClosed() {
        configured()
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val corrupted = commands()
        assertFalse(corrupted.configured())
        assertTrue(corrupted.send("000042", "ping").contains("Secure remote settings"))
        SecureStore(file) { key }.write("""{"version":1,"host":"https://dashboard.hologram.io","orgId":73,"apiKey":"local-only-key"}""")
        assertFalse(commands().configured())
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun storageFailureDoesNotPretendThatConfigurationWasSaved() {
        val failing = RemoteCommands(SecureStore(file) { throw IllegalStateException("secret-error") }, true)
        val failure = assertThrows(IllegalStateException::class.java) {
            failing.configure(RemoteCommands.Config(server.url("/").toString(), "73", "local-only-key"))
        }
        assertFalse(failure.message!!.contains("secret-error"))
        assertFalse(failing.configured())
        assertFalse(commands().configured())
    }

    @Test fun lookupRejectsEmptyAmbiguousMalformedAndFailedResultsWithoutPosting() {
        val active = configured()
        val invalid = listOf(
            """{"success":true,"data":[]}""",
            """{"success":true,"data":[{"id":314,"name":"000042"},{"id":315,"name":"000042"}]}""",
            """{"success":false,"error":"local-only-key","data":[{"id":314,"name":"000042"}]}""",
            """{"success":"true","data":[{"id":314,"name":"000042"}]}""",
            """{"success":true,"error":"failure","data":[{"id":314,"name":"000042"}]}""",
            """{"success":true,"data":[{"id":314,"name":"42"}]}""",
            """{"success":true,"data":[{"id":314,"name":42}]}""",
            """{"success":true,"data":[{"id":0,"name":"000042"}]}""",
            """{"success":true,"data":[{"id":"314","name":"000042"}]}""",
            """{"success":true,"data":[{"id":3.14,"name":"000042"}]}""",
            """{"success":true,"data":null}""", "not-json", "{}", "{} trailing"
        )
        // The server answers unexpected POSTs too, so a regression fails without hanging the test.
        val reply = java.util.concurrent.atomic.AtomicReference("")
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                MockResponse().setBody(if (request.method == "GET") reply.get() else """{"success":true}""")
        }
        invalid.forEach { body ->
            reply.set(body)
            val result = active.send("000042", "ping")
            assertFalse(body, result.contains("request accepted"))
            assertFalse(result.contains("local-only-key"))
            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
            assertNull(body, server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun lookupHttpFailureAndConnectionLossStayVisible() {
        val active = configured()
        server.enqueue(MockResponse().setResponseCode(401).setBody("local-only-key"))
        val unauthorized = active.send("000042", "ping")
        assertTrue(unauthorized.contains("HTTP 401"))
        assertFalse(unauthorized.contains("local-only-key"))
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertTrue(active.send("000042", "ping").contains("not confirmed"))
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun postRequiresSuccessfulHttpAndExplicitServiceAcceptance() {
        val active = configured()
        val responses = listOf(MockResponse().setResponseCode(503),
            MockResponse().setBody("""{"success":false,"error":"local-only-key"}"""),
            MockResponse().setBody("""{"success":"true"}"""),
            MockResponse().setBody("""{"success":true,"error":"failure"}"""),
            MockResponse().setResponseCode(204), MockResponse().setBody("broken"))
        responses.forEach { response ->
            lookup(); server.enqueue(response)
            val result = active.send("000042", "lost")
            assertFalse(result.contains("request accepted"))
            assertFalse(result.contains("local-only-key"))
            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
            assertEquals("POST", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun serviceCookiesAreNeverReturnedAndQueryValuesCannotInjectParameters() {
        val active = configured()
        val identity = "00 +&orgid=99/猫"
        server.enqueue(MockResponse().addHeader("Set-Cookie", "JSESSIONID=remote-cookie; Path=/")
            .setBody(JSONObject().put("success", true).put("data", org.json.JSONArray().put(
                JSONObject().put("id", 314).put("name", identity))).toString()))
        accepted()
        assertTrue(active.send(identity, "ping").contains("request accepted"))
        val lookupRequest = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals(identity, lookupRequest.requestUrl!!.queryParameter("name"))
        assertEquals(listOf("73"), lookupRequest.requestUrl!!.queryParameterValues("orgid"))
        assertEquals(2, lookupRequest.requestUrl!!.querySize)
        assertNull(lookupRequest.getHeader("Cookie"))
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Cookie"))
        lookup(); accepted()
        active.send("000042", "lost")
        repeat(2) { assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Cookie")) }
    }

    @Test fun lostPostConnectionFailureDoesNotRetryOrClaimAcceptance() {
        val active = configured()
        lookup()
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val result = active.send("000042", "lost")
        assertFalse(result.contains("request accepted"))
        assertTrue(result.contains("not confirmed"))
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertEquals("POST", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun oversizedLookupResponseNeverPosts() {
        val active = configured()
        server.enqueue(MockResponse().setBody(" ".repeat(1_000_001)))
        assertTrue(active.send("000042", "ping").contains("too large"))
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun lookupAndPostRedirectsNeverForwardCredentials() {
        val other = MockWebServer()
        other.start()
        try {
            val active = configured()
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.url("/lookup")))
            assertTrue(active.send("000042", "ping").contains("redirected"))
            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
            lookup()
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", other.url("/messages")))
            assertTrue(active.send("000042", "lost").contains("redirected"))
            repeat(2) { assertNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        } finally { other.shutdown() }
    }
}
