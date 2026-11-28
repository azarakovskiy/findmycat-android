package com.findmycat.app

import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveHomeTest {
    @Test fun authenticatedSocketMergesBothArraysAndRejectsMalformedMessagesAtomically() {
        val server = MockWebServer()
        val io = Executors.newSingleThreadScheduledExecutor()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val session = CloudSession(SecureStore(File(RuntimeEnvironment.getApplication().filesDir, "live")) { key }, true)
        val sockets = LinkedBlockingQueue<WebSocket>()
        val states = LinkedBlockingQueue<SessionState>()
        server.start()
        try {
            session.configure(server.url("/").toString())
            server.enqueue(MockResponse().addHeader("Set-Cookie", "JSESSIONID=live; Path=/api; HttpOnly").setBody("""{"id":3}"""))
            server.enqueue(MockResponse().setBody("""[{"id":7,"name":"Milo","uniqueId":"000042"}]"""))
            server.enqueue(MockResponse().setBody("[]"))
            assertTrue(session.login("cat@example.org", "test") is SessionState.Home)
            repeat(3) { server.takeRequest() }
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
            }))
            server.enqueue(MockResponse().setBody("""{"id":3}"""))
            server.enqueue(MockResponse().setBody("""[{"id":7,"name":"Milo","uniqueId":"000042"}]"""))
            server.enqueue(MockResponse().setBody("[]"))
            io.submit { session.startLive(io) { states.add(it) } }.get()
            val socket = sockets.poll(5, TimeUnit.SECONDS)!!
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/api/socket", request.path)
            assertEquals("JSESSIONID=live", request.getHeader("Cookie"))
            await(states) { it is SessionState.Home && it.connection == CloudConnection.LIVE }
            repeat(3) { server.takeRequest() }
            socket.send("""{"devices":[{"id":7,"name":"Earlier in message","uniqueId":"000042"},{"id":7,"name":"Updated","uniqueId":"000042"},{"id":8,"name":"Luna","uniqueId":"8"}],"positions":[{"id":9,"deviceId":7,"latitude":1,"longitude":1,"valid":true},{"id":10,"deviceId":7,"latitude":51.5,"longitude":-0.1,"valid":true}]}""")
            val updated = await(states) { it is SessionState.Home && it.devices.size == 2 } as SessionState.Home
            assertEquals(listOf("Updated", "Luna"), updated.devices.map { it.name })
            assertEquals(51.5, updated.positions.single().latitude!!, 0.0)
            assertEquals(10L, updated.positions.single().id)
            socket.send("""{"devices":[{"id":7,"name":"Must not apply","uniqueId":"000042"}],"positions":[{"deviceId":7}]}""")
            val invalid = await(states) { it is SessionState.Home && it.message != null } as SessionState.Home
            assertEquals("Updated", invalid.devices.first().name)
            assertEquals(1, invalid.positions.size)
            assertEquals(CloudConnection.STALE, invalid.connection)
            socket.send("""{"devices":[{"id":7,"name":"Recovered","uniqueId":"000042"}]}""")
            val recovered = await(states) { it is SessionState.Home && it.devices.first().name == "Recovered" } as SessionState.Home
            assertEquals(2, recovered.devices.size)
            assertEquals(CloudConnection.STALE, recovered.connection)
            assertEquals(invalid.message, recovered.message)
            session.stopLive()
        } finally { session.stopLive(); io.shutdownNow(); server.shutdown() }
    }

    private fun await(states: LinkedBlockingQueue<SessionState>, predicate: (SessionState) -> Boolean): SessionState {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < end) {
            val state = states.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (predicate(state)) return state
        }
        throw AssertionError("Expected live session state was not received")
    }
}
