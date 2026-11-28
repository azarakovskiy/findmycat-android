package com.findmycat.app

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HomeTestApp::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class ForegroundRecoveryTest {
    @get:org.junit.Rule val runtimeFailures = RuntimeThreadFailures()
    @Test(timeout = 60000) fun queuedSocketExpiryReturnsToSignInAfterStop() = queuedExpiry(false)
    @Test(timeout = 60000) fun queuedStorageFailureReturnsToSetupAfterStop() = queuedExpiry(true)

    private fun queuedExpiry(storageFailure: Boolean) {
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val server = MockWebServer()
        val sockets = LinkedBlockingQueue<WebSocket>()
        val handshakes = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/session" -> MockResponse().setBody("""{"id":3}""").addHeader("Set-Cookie", "JSESSIONID=expiry; Path=/api; HttpOnly")
                "/api/devices" -> MockResponse().setBody("""[{"id":7,"name":"Milo","uniqueId":"007"}]""")
                "/api/positions" -> MockResponse().setBody("[]")
                "/api/socket" -> if (handshakes.incrementAndGet() > 1) MockResponse().setResponseCode(401)
                    else MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
                    })
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { texts(activity.window.decorView).contains("Cloud setup") }
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await { activity.findViewById<View>(R.id.sign_in) != null }
            activity.findViewById<EditText>(R.id.email).setText("owner@example.org")
            activity.findViewById<EditText>(R.id.password).setText("test")
            activity.findViewById<View>(R.id.sign_in).performClick()
            await { texts(activity.window.decorView).contains("Live updates") }
            app.storageAvailable = !storageFailure
            sockets.poll(5, TimeUnit.SECONDS)!!.close(1001, "reconnect after expiry")
            // Real transport processes expiry while its UI callback remains queued.
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (app.session.state is SessionState.Home && System.nanoTime() < end) Thread.sleep(10)
            assertTrue(if (storageFailure) app.session.state is SessionState.Setup else app.session.state is SessionState.Login)
            assertNotNull(activity.findViewById<View>(R.id.tracker_map))
            controller.pause().stop()
            shadowOf(Looper.getMainLooper()).idle()
            controller.start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(activity.findViewById<View>(R.id.tracker_map))
            if (storageFailure) {
                assertNotNull(activity.findViewById<View>(R.id.save_endpoint))
                assertTrue(texts(activity.window.decorView).any { it.startsWith("Secure storage is unavailable") })
                assertEquals(server.url("/").toString(), activity.findViewById<EditText>(R.id.endpoint).text.toString())
            } else {
                assertNotNull("Expired Home must show sign in on return", activity.findViewById<View>(R.id.sign_in))
                assertTrue(texts(activity.window.decorView).contains("Your session expired. Sign in again."))
                assertEquals("owner@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
            }
        } finally { controller.pause().stop().destroy(); app.session.stopLive(); app.io.shutdownNow(); server.shutdown() }
    }

    @Test(timeout = 60000) fun foregroundReconciliationPreservesNonSecretDraftsAndEndpointEditing() {
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { activity.findViewById<View>(R.id.save_endpoint) != null }
            activity.findViewById<EditText>(R.id.endpoint).setText("https://draft.example.org")
            controller.pause().stop().start().resume()
            assertEquals("https://draft.example.org", activity.findViewById<EditText>(R.id.endpoint).text.toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await { activity.findViewById<View>(R.id.sign_in) != null }
            activity.findViewById<EditText>(R.id.email).setText("draft@example.org")
            activity.findViewById<EditText>(R.id.password).setText("do-not-retain")
            controller.pause().stop().start().resume()
            assertEquals("draft@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
            assertEquals("", activity.findViewById<EditText>(R.id.password).text.toString())
            activity.findViewById<View>(R.id.change_endpoint).performClick()
            val editor = activity.findViewById<EditText>(R.id.endpoint)
            editor.setText("https://editing.example.org")
            controller.pause().stop().start().resume()
            assertSame("Foreground return must leave the active editor in place", editor, activity.findViewById(R.id.endpoint))
            assertEquals("https://editing.example.org", editor.text.toString())
            activity.onBackPressed()
            assertNotNull(activity.findViewById<View>(R.id.sign_in))
            assertEquals("draft@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
        } finally { controller.pause().stop().destroy(); app.io.shutdownNow() }
    }

    @Test(timeout = 60000) fun recreatedEndpointEditorRendersAfterBackgroundRestore() {
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val saved = android.os.Bundle().apply {
            putString("endpoint", "https://editing.example.org")
            putBoolean("editingEndpoint", true)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create(saved)
        try {
            app.io.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            controller.start().resume().visible()
            assertEquals("https://editing.example.org", controller.get().findViewById<EditText>(R.id.endpoint).text.toString())
        } finally { controller.pause().stop().destroy(); app.io.shutdownNow() }
    }

    @Test(timeout = 60000) fun foregroundReturnWaitsForTheOwnedBusySignInOperation() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                gate.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(401)
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { activity.findViewById<View>(R.id.save_endpoint) != null }
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await { activity.findViewById<View>(R.id.sign_in) != null }
            activity.findViewById<EditText>(R.id.email).setText("busy@example.org")
            activity.findViewById<EditText>(R.id.password).setText("test")
            activity.findViewById<View>(R.id.sign_in).performClick()
            assertEquals("/api/session", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
            controller.pause().stop().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("A running sign-in must not expose a second submission", activity.findViewById<View>(R.id.sign_in))
            gate.countDown()
            await { activity.findViewById<View>(R.id.sign_in) != null }
            assertEquals("busy@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
            assertEquals("", activity.findViewById<EditText>(R.id.password).text.toString())
            assertTrue(texts(activity.window.decorView).contains("Sign-in failed. Check your email and password."))
        } finally { gate.countDown(); controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown() }
    }

    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun await(check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        }
        fail("Expected foreground state was not shown")
    }
}
