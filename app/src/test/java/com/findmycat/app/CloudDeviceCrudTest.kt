package com.findmycat.app

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
class CloudDeviceCrudTest {
    private val server = MockWebServer()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var file: File
    private fun session() = CloudSession(SecureStore(file) { key }, allowLoopback = true)

    @Before fun start() {
        server.start()
        file = File(RuntimeEnvironment.getApplication().filesDir, "crud-session")
        file.delete()
    }

    @After fun stop() { server.shutdown(); file.delete() }

    private fun reply(body: String) { server.enqueue(MockResponse().setBody(body)) }
    private fun initialDevices() = """[{"id":7,"name":"Milo","uniqueId":"000042","attributes":{"emoji":"🐈"}}]"""
    private fun initialPositions() = """[{"id":9,"deviceId":7,"latitude":51.5,"longitude":-0.1,"valid":true}]"""

    private fun signedIn(account: Long = 3): CloudSession {
        val active = session()
        active.configure(server.url("/").toString())
        server.enqueue(MockResponse().setBody("""{"id":$account}""")
            .addHeader("Set-Cookie", "JSESSIONID=local-session; Path=/api; HttpOnly"))
        reply(initialDevices())
        reply(initialPositions())
        assertTrue(active.login("owner@example.org", "private-password") is SessionState.Home)
        repeat(3) { takeRequest() }
        return active
    }

    private fun takeRequest(): RecordedRequest = server.takeRequest(3, TimeUnit.SECONDS)
        ?: throw AssertionError("Missing cloud request")

    private fun assertRequest(method: String, path: String): RecordedRequest = takeRequest().also {
        assertEquals(method, it.method)
        assertEquals(path, it.path)
        assertEquals("JSESSIONID=local-session", it.getHeader("Cookie"))
        if (path == "/api/socket") assertEquals("websocket", it.getHeader("Upgrade"))
        else assertEquals("application/json", it.getHeader("Accept"))
    }

    private fun assertReload() {
        assertRequest("GET", "/api/devices")
        assertRequest("GET", "/api/positions")
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun createSendsJsonAndPublishesOnlyAuthoritativeDevicesAndPositions() {
        val active = signedIn()
        // The mutation response is not the authoritative list and need not be JSON.
        server.enqueue(MockResponse().setResponseCode(201).setBody("accepted"))
        reply("""[{"id":8,"name":"Server name","uniqueId":"000009","attributes":{"emoji":"🐈‍⬛"}}]""")
        reply("""[{"id":10,"deviceId":8,"latitude":52,"longitude":1,"valid":true}]""")
        val home = active.saveDevice(null, "  Miso & \"friend\"  ", " 000009 ", "🐈‍⬛") as SessionState.Home
        assertTrue(active.mutationAccepted)
        val request = assertRequest("POST", "/api/devices")
        assertEquals("application/json; charset=utf-8", request.getHeader("Content-Type"))
        val json = JSONObject(request.body.readUtf8())
        assertEquals(3, json.length())
        assertFalse(json.has("id"))
        assertEquals("  Miso & \"friend\"  ", json.getString("name"))
        assertEquals(" 000009 ", json.get("uniqueId"))
        assertEquals(1, json.getJSONObject("attributes").length())
        assertEquals("🐈‍⬛", json.getJSONObject("attributes").getString("emoji"))
        assertEquals("Server name", home.devices.single().name)
        assertEquals("000009", home.devices.single().uniqueId)
        assertEquals(8L, home.positions.single().deviceId)
        assertNull(home.message)
        assertReload()
    }

    @Test fun accountScopeNeedsValidatedHomeAndSurvivesCookieAndEmailChanges() {
        val active = session()
        assertNull(active.accountScope())
        active.configure(server.url("/").toString())
        assertNull(active.accountScope())
        val authenticated = signedIn()
        val expected = "${server.url("/")}#account=3"
        assertEquals(expected, authenticated.accountScope())
        assertNull(session().accountScope())
        reply("""{"id":3}""")
        reply(initialDevices())
        reply(initialPositions())
        val restarted = session()
        assertTrue(restarted.restore() is SessionState.Home)
        repeat(3) { assertEquals("JSESSIONID=local-session", takeRequest().getHeader("Cookie")) }
        assertEquals(expected, restarted.accountScope())
        server.enqueue(MockResponse().setBody("""{"id":3}""")
            .addHeader("Set-Cookie", "JSESSIONID=rotated; Path=/api; HttpOnly"))
        reply(initialDevices())
        reply(initialPositions())
        assertTrue(restarted.login("new-address@example.org", "test") is SessionState.Home)
        repeat(3) { takeRequest() }
        assertEquals(expected, restarted.accountScope())
        assertNotEquals(expected, signedIn(account = 4).accountScope())
        restarted.configure("https://other.example.org")
        assertNull(restarted.accountScope())
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun unvalidatedSavedAccountCannotMutateOrExposeAnAccountScope() {
        signedIn()
        server.enqueue(MockResponse().setResponseCode(503))
        val unvalidated = session()
        assertTrue(unvalidated.restore() is SessionState.Login)
        assertRequest("GET", "/api/session")
        assertNull(unvalidated.accountScope())
        assertTrue(unvalidated.saveDevice(null, "Miso", "000009", "🐱") is SessionState.Login)
        assertTrue(unvalidated.removeDevice(7) is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun editUsesPutWithNumericIdAndAcceptsEmpty204BeforeReloading() {
        val active = signedIn()
        server.enqueue(MockResponse().setResponseCode(204))
        reply("""[{"id":7,"name":"Milo II","uniqueId":"000042","attributes":{"emoji":"🐱"}}]""")
        reply("[]")
        val home = active.saveDevice(7, "Milo II", "000042", "🐱") as SessionState.Home
        assertTrue(active.mutationAccepted)
        val json = JSONObject(assertRequest("PUT", "/api/devices/7").body.readUtf8())
        assertEquals(4, json.length())
        assertEquals(7L, json.getLong("id"))
        assertTrue(json.get("id") is Number)
        assertEquals("Milo II", json.getString("name"))
        assertEquals("000042", json.get("uniqueId"))
        assertEquals("🐱", json.getJSONObject("attributes").getString("emoji"))
        assertEquals("Milo II", home.devices.single().name)
        assertTrue(home.positions.isEmpty())
        assertNull(home.message)
        assertReload()
    }

    private fun mutations(): List<Pair<String, (CloudSession) -> SessionState>> = listOf(
        "POST" to { active: CloudSession -> active.saveDevice(null, "Miso", "000009", "🐱") },
        "PUT" to { active: CloudSession -> active.saveDevice(7, "Milo II", "000042", "🐱") },
        "DELETE" to { active: CloudSession -> active.removeDevice(7) }
    )

    private fun assertMutation(method: String) =
        assertRequest(method, if (method == "POST") "/api/devices" else "/api/devices/7")

    private fun assertKnownData(before: SessionState.Home, after: SessionState.Home) {
        assertEquals(before.devices, after.devices)
        assertEquals(before.positions, after.positions)
        assertEquals(CloudConnection.STALE, after.connection)
    }

    @Test fun blankFieldsInvalidEmojiAndNonpositiveIdsNeverSendMutations() {
        val active = signedIn()
        val before = active.state as SessionState.Home
        listOf(
            Triple("", "000009", "🐱"), Triple(" \t\n", "000009", "🐱"),
            Triple("Miso", "", "🐱"), Triple("Miso", " \t\n", "🐱"),
            Triple("Miso", "000009", ""), Triple("Miso", "000009", "  "),
            Triple("Miso", "000009", "🐱\n"), Triple("Miso", "000009", "🐱".repeat(33)),
            Triple("Miso", "000009", "\uD800")
        ).forEach { (name, uniqueId, emoji) ->
            val home = active.saveDevice(null, name, uniqueId, emoji) as SessionState.Home
            assertFalse(active.mutationAccepted)
            assertKnownData(before, home)
            assertFalse(home.message.isNullOrBlank())
        }
        listOf(0L, -1L, Long.MIN_VALUE).forEach { id ->
            assertKnownData(before, active.saveDevice(id, "Milo", "000042", "🐱") as SessionState.Home)
            assertFalse(active.mutationAccepted)
            assertKnownData(before, active.removeDevice(id) as SessionState.Home)
            assertFalse(active.mutationAccepted)
        }
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun setupAndSignedOutSessionsCannotCreateEditOrRemove() {
        val active = session()
        mutations().forEach { (_, mutate) -> assertTrue(mutate(active) is SessionState.Setup) }
        active.configure(server.url("/").toString())
        mutations().forEach { (_, mutate) -> assertTrue(mutate(active) is SessionState.Login) }
        assertNull(active.accountScope())
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun rejectedMutationsKeepKnownDevicesAndNeverReportSuccessOrReload() {
        mutations().forEach { (method, mutate) ->
            listOf(409, 503).forEach { status ->
                val active = signedIn()
                val before = active.state as SessionState.Home
                server.enqueue(MockResponse().setResponseCode(status))
                val home = mutate(active) as SessionState.Home
                assertFalse(active.mutationAccepted)
                assertKnownData(before, home)
                assertEquals("Could not confirm the device change. Refresh before retrying.", home.message)
                assertMutation(method)
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test fun expiredMutationsReturnToLoginAndClearSavedAuthorization() {
        mutations().forEach { (method, mutate) ->
            listOf(401, 403).forEach { status ->
                val active = signedIn()
                server.enqueue(MockResponse().setResponseCode(status))
                val login = mutate(active) as SessionState.Login
                assertFalse(active.mutationAccepted)
                assertEquals("Your session expired. Sign in again.", login.message)
                assertEquals("owner@example.org", login.email)
                assertNull(active.accountScope())
                assertMutation(method)
                assertTrue(session().restore() is SessionState.Login)
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test fun successfulMutationsWithUnavailableReloadReportTheChangeWithoutInventingNewState() {
        mutations().forEach { (method, mutate) ->
            val active = signedIn()
            val before = active.state as SessionState.Home
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(503))
            val home = mutate(active) as SessionState.Home
            assertTrue(active.mutationAccepted)
            assertKnownData(before, home)
            val completed = if (method == "DELETE") "Device removed." else "Device saved."
            assertEquals("$completed Cloud reload failed. Known data may be stale. Refresh to reload.", home.message)
            assertMutation(method)
            assertRequest("GET", "/api/devices")
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun malformedReloadsKeepBothKnownListsAndStillReportTheConfirmedSave() {
        listOf(false, true).forEach { failPositions ->
            val active = signedIn()
            val before = active.state as SessionState.Home
            server.enqueue(MockResponse().setResponseCode(204))
            reply(if (failPositions) "[]" else "broken")
            if (failPositions) reply("broken")
            val home = active.saveDevice(7, "Changed", "000042", "🐱") as SessionState.Home
            assertTrue(active.mutationAccepted)
            assertKnownData(before, home)
            assertTrue(home.message!!.startsWith("Device saved. Cloud reload failed."))
            assertMutation("PUT")
            assertRequest("GET", "/api/devices")
            if (failPositions) assertRequest("GET", "/api/positions")
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun successfulMutationFollowedByExpiredReloadStillReportsTheConfirmedChange() {
        mutations().forEach { (method, mutate) ->
            val active = signedIn()
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(401))
            val login = mutate(active) as SessionState.Login
            assertTrue(active.mutationAccepted)
            val completed = if (method == "DELETE") "Device removed." else "Device saved."
            assertTrue(login.message!!.startsWith(completed))
            assertTrue(login.message!!.contains("expired"))
            assertNull(active.accountScope())
            assertMutation(method)
            assertRequest("GET", "/api/devices")
            assertTrue(session().restore() is SessionState.Login)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun mutationResponseCookieRevocationStopsReloadButPreservesTheConfirmedOutcome() {
        val active = signedIn()
        server.enqueue(MockResponse().setResponseCode(204)
            .addHeader("Set-Cookie", "JSESSIONID=deleted; Path=/api; Max-Age=0"))
        val login = active.removeDevice(7) as SessionState.Login
        assertTrue(active.mutationAccepted)
        assertTrue(login.message!!.startsWith("Device removed."))
        assertTrue(login.message!!.contains("expired"))
        assertNull(active.accountScope())
        assertMutation("DELETE")
        assertTrue(session().restore() is SessionState.Login)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun everySuccessfulStatusAcceptsAnEmptyCreateResponseAndReloads() {
        listOf(200, 201, 202, 204, 206, 299).forEach { status ->
            val active = signedIn()
            server.enqueue(MockResponse().setResponseCode(status))
            reply("[]")
            reply("[]")
            val home = active.saveDevice(null, "Miso", "000009", "🐱") as SessionState.Home
            assertTrue(active.mutationAccepted)
            assertTrue(home.devices.isEmpty())
            assertNull(home.message)
            assertMutation("POST")
            assertReload()
        }
    }

    @Test fun droppedMutationResponsesKeepKnownDataAndDoNotClaimAcceptanceOrRetry() {
        mutations().forEach { (method, mutate) ->
            val active = signedIn()
            val before = active.state as SessionState.Home
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val home = mutate(active) as SessionState.Home
            assertFalse(active.mutationAccepted)
            assertKnownData(before, home)
            assertEquals("Could not confirm the device change. Refresh before retrying.", home.message)
            assertMutation(method)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun everyNewSaveAndRemoveResetsThePreviousAcceptanceEvenBeforeValidation() {
        val active = signedIn()
        repeat(2) { attempt ->
            server.enqueue(MockResponse().setResponseCode(204))
            reply(initialDevices())
            reply(initialPositions())
            active.saveDevice(7, "Milo", "000042", "🐱")
            assertTrue(active.mutationAccepted)
            assertMutation("PUT")
            assertReload()
            if (attempt == 0) active.saveDevice(null, "", "000009", "🐱") else active.removeDevice(0)
            assertFalse(active.mutationAccepted)
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun accountScopeDiffersAcrossOriginsEvenForTheSameAccount() {
        val first = signedIn()
        val other = MockWebServer()
        other.start()
        try {
            val second = session()
            second.configure(other.url("/").toString())
            other.enqueue(MockResponse().setBody("""{"id":3}""")
                .addHeader("Set-Cookie", "JSESSIONID=other-session; Path=/api; HttpOnly"))
            other.enqueue(MockResponse().setBody(initialDevices()))
            other.enqueue(MockResponse().setBody(initialPositions()))
            assertTrue(second.login("owner@example.org", "test") is SessionState.Home)
            assertNotEquals(first.accountScope(), second.accountScope())
            assertEquals("${other.url("/")}#account=3", second.accountScope())
        } finally { other.shutdown() }
    }

    @Test fun acceptanceIsVisibleBeforeTheAuthoritativeReloadFinishes() {
        val active = signedIn()
        val reloading = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val io = java.util.concurrent.Executors.newSingleThreadExecutor()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST") return MockResponse().setResponseCode(204)
                reloading.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(503)
            }
        }
        try {
            val pending = io.submit<SessionState> { active.saveDevice(null, "Miso", "000009", "🐱") }
            assertTrue(reloading.await(5, TimeUnit.SECONDS))
            assertTrue(active.mutationAccepted)
            assertFalse(pending.isDone)
            release.countDown()
            val home = pending.get(5, TimeUnit.SECONDS) as SessionState.Home
            assertTrue(home.message!!.startsWith("Device saved. Cloud reload failed."))
            assertMutation("POST")
            assertRequest("GET", "/api/devices")
        } finally { release.countDown(); io.shutdownNow() }
    }

    @Test fun mutationStopsLiveSocketWithoutPublishingObsoleteCallbacks() {
        val active = signedIn()
        val states = java.util.concurrent.LinkedBlockingQueue<SessionState>()
        val closed = java.util.concurrent.CountDownLatch(1)
        val io = java.util.concurrent.ScheduledThreadPoolExecutor(1)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.countDown() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
        }))
        reply("""{"id":3}""")
        reply(initialDevices())
        reply(initialPositions())
        try {
            io.submit { active.startLive(io) { states.add(it) } }.get(5, TimeUnit.SECONDS)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var live = false
            while (!live && System.nanoTime() < deadline) {
                val next = states.poll(100, TimeUnit.MILLISECONDS)
                live = next is SessionState.Home && next.connection == CloudConnection.LIVE
            }
            assertTrue("The cloud socket did not become live", live)
            assertRequest("GET", "/api/socket")
            assertRequest("GET", "/api/session")
            assertReload()
            states.clear()
            server.enqueue(MockResponse().setResponseCode(204))
            reply("[]")
            reply("[]")
            val home = io.submit<SessionState> { active.removeDevice(7) }.get(5, TimeUnit.SECONDS) as SessionState.Home
            assertTrue(active.mutationAccepted)
            assertTrue(home.devices.isEmpty())
            assertEquals(CloudConnection.STALE, home.connection)
            assertTrue("The mutation left its live socket open", closed.await(5, TimeUnit.SECONDS))
            io.submit {}.get(5, TimeUnit.SECONDS)
            assertNull(states.poll(100, TimeUnit.MILLISECONDS))
            assertTrue((active.state as SessionState.Home).devices.isEmpty())
            assertMutation("DELETE")
            assertReload()
        } finally { active.stopLive(); io.shutdownNow() }
    }

    @Test fun removeUsesDeleteWithNoBodyAndReloadsAfterEmpty204() {
        val active = signedIn()
        server.enqueue(MockResponse().setResponseCode(204))
        reply("[]")
        reply("[]")
        val home = active.removeDevice(7) as SessionState.Home
        assertTrue(active.mutationAccepted)
        assertEquals(0L, assertRequest("DELETE", "/api/devices/7").bodySize)
        assertTrue(home.devices.isEmpty())
        assertTrue(home.positions.isEmpty())
        assertNull(home.message)
        assertReload()
    }
}
