package com.findmycat.app

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

open class SessionTestApp : FindMyCatApp() {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    var storageAvailable = true
    override fun createSession() = CloudSession(SecureStore(File(noBackupFilesDir, "ui-session")) {
        check(storageAvailable) { "Test keystore unavailable" }; key
    }, allowLoopback = true)
    override fun createAssociations() = TrackerAssociations(SecureStore(File(noBackupFilesDir, "ui-associations")) { key })
    var tileOrigin = "http://127.0.0.1:9"
    override fun createTileSource(): org.mapsforge.map.layer.download.tilesource.TileSource {
        val production = super.createTileSource()
        return object : org.mapsforge.map.layer.download.tilesource.TileSource by production {
            override fun getTileUrl(tile: org.mapsforge.core.model.Tile) =
                java.net.URL("$tileOrigin/${tile.zoomLevel}/${tile.tileX}/${tile.tileY}.png")
            override fun getTimeoutConnect() = 200
            override fun getTimeoutRead() = 200
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = SessionTestApp::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class MainActivityTest {
    @get:org.junit.Rule val runtimeFailures = RuntimeThreadFailures()
    private fun await(activity: MainActivity, expected: String) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (texts(activity.window.decorView).any { it == expected }) return
            Thread.sleep(10)
        }
        fail("Missing UI text: $expected; shown: ${texts(activity.window.decorView)}")
    }
    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
    @Test
    @Config(sdk = [26, 34], application = FindMyCatApp::class)
    fun productionActivityRequiresSetupAndRejectsCleartext() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await(activity, "Cloud setup")
            assertFalse(activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
            assertFalse(activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC != 0)
            activity.findViewById<EditText>(R.id.endpoint).setText("http://127.0.0.1:12345")
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity, "Enter an HTTPS origin without a path, credentials, query or fragment.")
            assertNotNull(activity.findViewById<View>(R.id.save_endpoint))
        } finally {
            controller.pause().stop().destroy()
            (activity.application as FindMyCatApp).io.shutdownNow()
        }
    }

    @Test fun passwordNeverEntersSavedActivityState() {
        val app = RuntimeEnvironment.getApplication() as SessionTestApp
        File(app.noBackupFilesDir, "ui-session").delete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await(activity, "Cloud setup")
            activity.findViewById<EditText>(R.id.endpoint).setText("https://example.org")
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity, "Sign in")
            activity.findViewById<EditText>(R.id.email).setText("draft@example.org")
            activity.findViewById<EditText>(R.id.password).setText("do-not-save")
            assertFalse(activity.findViewById<EditText>(R.id.password).isSaveEnabled)
            val bundle = android.os.Bundle()
            controller.saveInstanceState(bundle).pause().stop().destroy()
            val restarted = Robolectric.buildActivity(MainActivity::class.java).create(bundle).start().restoreInstanceState(bundle).resume().visible()
            try {
                await(restarted.get(), "Sign in")
                assertEquals("draft@example.org", restarted.get().findViewById<EditText>(R.id.email).text.toString())
                assertEquals("", restarted.get().findViewById<EditText>(R.id.password).text.toString())
            } finally { restarted.pause().stop().destroy() }
        } finally {
            if (!activity.isDestroyed) controller.pause().stop().destroy()
            app.io.shutdownNow()
        }
    }

    @Test(timeout = 60000) fun returningAfterBackgroundSignInFailureDoesNotStayOnLoading() {
        val server = MockWebServer()
        server.start()
        val app = RuntimeEnvironment.getApplication() as SessionTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await(activity, "Cloud setup")
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity, "Sign in")
            activity.findViewById<EditText>(R.id.email).setText("owner@example.org")
            activity.findViewById<EditText>(R.id.password).setText("test")
            server.enqueue(MockResponse().setResponseCode(401).setHeadersDelay(1, TimeUnit.SECONDS))
            activity.findViewById<View>(R.id.sign_in).performClick()
            assertEquals("/api/session", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
            controller.pause().stop()
            app.io.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            controller.start().resume()
            await(activity, "Sign-in failed. Check your email and password.")
            assertEquals("owner@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
            assertEquals("", activity.findViewById<EditText>(R.id.password).text.toString())
        } finally { controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown() }
    }

    @Test fun setupLoginHomeAndRestartUseRealCloudSession() {
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.QueueDispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (request.path == "/api/socket") MockResponse().setResponseCode(503) else super.dispatch(request)
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as SessionTestApp
        File(app.noBackupFilesDir, "ui-session").delete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await(activity, "Cloud setup")
            val endpoint = activity.findViewById<EditText>(R.id.endpoint)
            endpoint.setText("http://public.example.org")
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity, "Enter an HTTPS origin without a path, credentials, query or fragment.")
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity, "Sign in")
            activity.findViewById<EditText>(R.id.email).setText("cat@example.org")
            activity.findViewById<EditText>(R.id.password).setText("bad-password")
            server.enqueue(MockResponse().setResponseCode(401))
            activity.findViewById<View>(R.id.sign_in).performClick()
            await(activity, "Sign-in failed. Check your email and password.")
            assertEquals("cat@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
            assertEquals("", activity.findViewById<EditText>(R.id.password).text.toString())
            server.takeRequest()
            server.enqueue(MockResponse().addHeader("Set-Cookie", "JSESSIONID=ui-test; Path=/; HttpOnly").setBody("""{"id":3}"""))
            server.enqueue(MockResponse().setBody("""[{"id":7,"name":"Milo","uniqueId":"000042"}]"""))
            server.enqueue(MockResponse().setBody("[]"))
            activity.findViewById<EditText>(R.id.password).setText("correct-test-password")
            activity.findViewById<View>(R.id.sign_in).performClick()
            await(activity, "Home")
            assertTrue(texts(activity.window.decorView).any { it.contains("Milo") && it.contains("000042") })
            activity.findViewById<View>(R.id.change_endpoint).performClick()
            await(activity, "Cloud setup")
            activity.onBackPressed()
            await(activity, "Home")
            controller.pause().stop().destroy()
            while (server.takeRequest(200, TimeUnit.MILLISECONDS) != null) { /* Drain the old foreground's requests. */ }
            server.enqueue(MockResponse().setBody("""{"id":3}"""))
            server.enqueue(MockResponse().setBody("[]"))
            server.enqueue(MockResponse().setBody("[]"))
            val restarted = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                await(restarted.get(), "Home")
                val validation = server.takeRequest()
                assertEquals("GET /api/session HTTP/1.1", validation.requestLine)
                assertEquals("JSESSIONID=ui-test", validation.getHeader("Cookie"))
                await(restarted.get(), "No trackers in this account.")
            } finally { restarted.pause().stop().destroy() }
        } finally {
            if (!activity.isDestroyed) controller.pause().stop().destroy()
            app.io.shutdownNow()
            server.shutdown()
        }
    }
}
