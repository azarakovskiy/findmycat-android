package com.findmycat.app

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.Closeable
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveRecoveryTest {
    private class Cloud : Closeable {
        val server = MockWebServer()
        val states = LinkedBlockingQueue<SessionState>()
        val sockets = LinkedBlockingQueue<WebSocket>()
        val delays = LinkedBlockingQueue<Long>()
        val validationGate = java.util.concurrent.CountDownLatch(1)
        val io = object : ScheduledThreadPoolExecutor(1) {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
                if (delay <= 0) return super.schedule(command, delay, unit)
                delays.add(unit.toSeconds(delay))
                return super.schedule(command, 30, TimeUnit.MILLISECONDS)
            }
        }.apply { removeOnCancelPolicy = true }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val session = CloudSession(SecureStore(File(RuntimeEnvironment.getApplication().filesDir, "recovery")) { key }, true)
        @Volatile var devices = """[{"id":7,"name":"Milo","uniqueId":"000042"}]"""
        @Volatile var socketCode = 101
        @Volatile var sessionCode = 200
        @Volatile var malformedDevices = false
        @Volatile var slowValidation = false
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/session" -> {
                        if (slowValidation) validationGate.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(sessionCode).setBody("""{"id":3}""")
                            .addHeader("Set-Cookie", "JSESSIONID=recovery; Path=/api; HttpOnly")
                    }
                    "/api/devices" -> MockResponse().setBody(if (malformedDevices) "not-json" else devices)
                    "/api/positions" -> MockResponse().setBody("[]")
                    "/api/socket" -> if (socketCode != 101) MockResponse().setResponseCode(socketCode)
                        else MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
                        })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            session.configure(server.url("/").toString())
            assertTrue(session.login("owner@example.org", "test") is SessionState.Home)
            repeat(3) { server.takeRequest() }
        }
        fun start() { io.submit { session.startLive(io) { states.add(it) } }.get(5, TimeUnit.SECONDS) }
        fun await(predicate: (SessionState) -> Boolean): SessionState {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (System.nanoTime() < end) {
                val state = states.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (predicate(state)) return state
            }
            throw AssertionError("Missing expected cloud state; current=${session.state}")
        }
        fun live() = await { it is SessionState.Home && it.connection == CloudConnection.LIVE }
        override fun close() { session.stopLive(); validationGate.countDown(); io.shutdownNow(); server.shutdown() }
    }

    @Test fun disconnectRetainsKnownDataThenReloadsAuthoritativeStateWithoutDuplicates() = Cloud().use { cloud ->
        cloud.start(); cloud.live()
        val first = cloud.sockets.poll(5, TimeUnit.SECONDS)!!
        cloud.devices = """[{"id":8,"name":"Luna","uniqueId":"000008"}]"""
        first.close(1001, "test disconnect")
        val stale = cloud.await { it is SessionState.Home && it.connection == CloudConnection.STALE } as SessionState.Home
        assertEquals("Milo", stale.devices.single().name)
        val live = cloud.live() as SessionState.Home
        assertEquals(listOf(8L), live.devices.map { it.id })
        assertEquals("000008", live.devices.single().uniqueId)
        val requests = mutableListOf<RecordedRequest>()
        while (true) { requests.add(cloud.server.takeRequest(100, TimeUnit.MILLISECONDS) ?: break) }
        assertEquals(listOf("/api/socket", "/api/session", "/api/devices", "/api/positions", "/api/socket", "/api/session", "/api/devices", "/api/positions"), requests.map { it.path })
        assertTrue(requests.all { it.getHeader("Cookie") == "JSESSIONID=recovery" })
    }

    @Test fun socketExpiryRequiresSignInAndDoesNotRetry() = Cloud().use { cloud ->
        cloud.socketCode = 401
        cloud.start()
        val login = cloud.await { it is SessionState.Login } as SessionState.Login
        assertTrue(login.message!!.contains("expired"))
        assertEquals("owner@example.org", login.email)
        assertTrue(cloud.delays.isEmpty())
        assertTrue(cloud.session.refresh() is SessionState.Login)
        assertEquals("/api/socket", cloud.server.takeRequest().path)
        assertNull(cloud.server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun authoritativeReloadExpiryAlsoClosesTheSocket() = Cloud().use { cloud ->
        cloud.sessionCode = 403
        cloud.start()
        assertTrue((cloud.await { it is SessionState.Login } as SessionState.Login).message!!.contains("expired"))
        assertTrue(cloud.delays.isEmpty())
        assertEquals("/api/socket", cloud.server.takeRequest().path)
        assertEquals("/api/session", cloud.server.takeRequest().path)
        assertNull(cloud.server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun retryIsBoundedAndExplicitRefreshPreservesKnownDataOnParseFailure() = Cloud().use { cloud ->
        cloud.socketCode = 503
        cloud.start()
        val error = cloud.await { it is SessionState.Home && it.connection == CloudConnection.ERROR } as SessionState.Home
        assertEquals("Milo", error.devices.single().name)
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L), cloud.delays.toList())
        repeat(6) { assertEquals("/api/socket", cloud.server.takeRequest().path) }
        assertNull(cloud.server.takeRequest(150, TimeUnit.MILLISECONDS))
        cloud.malformedDevices = true
        val refresh = cloud.session.refresh() as SessionState.Home
        assertEquals(CloudConnection.STALE, refresh.connection)
        assertEquals("Milo", refresh.devices.single().name)
    }

    @Test fun stopCancelsAnInFlightReloadAndCannotReviveAnObsoleteOwner() = Cloud().use { cloud ->
        cloud.slowValidation = true
        cloud.start()
        assertEquals("/api/socket", cloud.server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        assertEquals("/api/session", cloud.server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        cloud.session.stopLive()
        cloud.io.submit {}.get(3, TimeUnit.SECONDS)
        cloud.states.clear()
        assertTrue(cloud.session.configure("https://other.example.org") is SessionState.Login)
        cloud.sockets.poll(1, TimeUnit.SECONDS)?.send("""{"devices":[{"id":7,"name":"Obsolete","uniqueId":"7"}]}""")
        Thread.sleep(150)
        assertTrue(cloud.session.state is SessionState.Login)
        assertTrue(cloud.states.isEmpty())
        assertTrue(cloud.delays.isEmpty())
        assertNull(cloud.server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test fun binaryPayloadIsRejectedWithoutLosingKnownHome() = Cloud().use { cloud ->
        cloud.start(); cloud.live()
        cloud.sockets.poll(5, TimeUnit.SECONDS)!!.send("not-json".encodeUtf8())
        val state = cloud.await { it is SessionState.Home && it.connection == CloudConnection.STALE } as SessionState.Home
        assertEquals("Milo", state.devices.single().name)
        assertTrue(state.message!!.contains("Invalid live update"))
    }

    @Test fun successfulRecoveryResetsTheConsecutiveFailureBudget() = Cloud().use { cloud ->
        cloud.start(); cloud.live()
        repeat(7) {
            cloud.sockets.poll(5, TimeUnit.SECONDS)!!.close(1001, "temporary loss")
            cloud.live()
        }
        assertEquals(List(7) { 1L }, cloud.delays.toList())
        assertEquals("Milo", (cloud.session.state as SessionState.Home).devices.single().name)
    }

    @Test fun trailingGarbageIsNotAcceptedAsAValidLiveMessage() = Cloud().use { cloud ->
        cloud.start(); cloud.live()
        cloud.sockets.poll(5, TimeUnit.SECONDS)!!.send("""{"devices":[]} trailing garbage""")
        val stale = cloud.await { it is SessionState.Home && it.connection == CloudConnection.STALE } as SessionState.Home
        assertEquals("Milo", stale.devices.single().name)
        assertTrue(stale.message!!.contains("Invalid live update"))
    }
}
