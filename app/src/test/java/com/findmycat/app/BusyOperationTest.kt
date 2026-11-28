package com.findmycat.app

import android.os.Looper
import android.view.View
import android.widget.EditText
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
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HomeTestApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BusyOperationTest {
    @get:org.junit.Rule val runtimeFailures = RuntimeThreadFailures()

    @Test(timeout = 60000) fun endpointDraftWaitsForHeldRefreshThenSavesWhenEnabled() = heldRefresh()
    @Test(timeout = 60000) fun nativeBackRebuildsBusyHomeAndEditorWithConsistentControls() = heldRefresh(back = true)
    @Test(timeout = 60000) fun expiredRefreshRetainsDraftUntilSaveOrNativeBack() = heldRefresh(expire = true)

    private fun heldRefresh(back: Boolean = false, expire: Boolean = false) {
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val server = MockWebServer()
        val hold = AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/session" -> MockResponse().setBody("""{"id":3}""")
                    .addHeader("Set-Cookie", "JSESSIONID=busy; Path=/api; HttpOnly")
                "/api/devices" -> {
                    if (hold.get()) { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                    if (hold.get() && expire) MockResponse().setResponseCode(401)
                    else MockResponse().setBody("""[{"id":7,"name":"Milo","uniqueId":"007"}]""")
                }
                "/api/positions" -> MockResponse().setBody("[]")
                "/api/socket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { activity.findViewById<View>(R.id.save_endpoint) != null }
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await { activity.findViewById<View>(R.id.sign_in) != null }
            activity.findViewById<EditText>(R.id.email).setText("owner@example.org")
            activity.findViewById<EditText>(R.id.password).setText("test")
            activity.findViewById<View>(R.id.sign_in).performClick()
            await { (app.session.state as? SessionState.Home)?.connection == CloudConnection.LIVE }
            hold.set(true)
            activity.findViewById<View>(R.id.refresh).performClick()
            assertTrue("Refresh must reach real HTTP before editing", entered.await(5, TimeUnit.SECONDS))
            assertTrue(activity.findViewById<View>(R.id.change_endpoint).isEnabled)
            activity.findViewById<View>(R.id.change_endpoint).performClick()
            if (back) {
                activity.onBackPressed()
                assertNotNull(activity.findViewById<View>(R.id.tracker_map))
                assertFalse("Native Back must not enable a second Refresh", activity.findViewById<View>(R.id.refresh).isEnabled)
                assertTrue(activity.findViewById<View>(R.id.drawer_toggle).isEnabled)
                assertTrue(activity.findViewById<View>(R.id.user_location).isEnabled)
                assertTrue(activity.findViewById<View>(R.id.map_notices).isEnabled)
                assertTrue(activity.findViewById<View>(R.id.change_endpoint).isEnabled)
                activity.findViewById<View>(R.id.refresh).performClick()
                activity.findViewById<View>(R.id.change_endpoint).performClick()
            }
            var editor = activity.findViewById<EditText>(R.id.endpoint)
            editor.setText("https://changed.example.org")
            val save = activity.findViewById<View>(R.id.save_endpoint)
            assertFalse("Save cannot accept configuration while Refresh owns I/O", save.isEnabled)
            // Even direct accessibility/test dispatch must not clear ownership before acceptance.
            save.performClick()
            assertSame(editor, activity.findViewById(R.id.endpoint))
            controller.pause().stop().start().resume()
            assertSame("Busy foreground return must preserve the editor", editor, activity.findViewById(R.id.endpoint))
            assertFalse(save.isEnabled)
            release.countDown()
            app.io.submit {}.get(10, TimeUnit.SECONDS)
            if (expire) {
                // REST has expired, but the Activity completion is still queued.
                activity.onBackPressed()
                assertFalse(activity.findViewById<View>(R.id.sign_in).isEnabled)
                assertFalse(activity.findViewById<View>(R.id.retry_session).isEnabled)
                val password = activity.findViewById<EditText>(R.id.password)
                password.setText("not-submitted")
                activity.findViewById<View>(R.id.sign_in).performClick()
                assertEquals("not-submitted", password.text.toString())
                activity.findViewById<View>(R.id.retry_session).performClick()
                assertTrue(activity.findViewById<View>(R.id.change_endpoint).isEnabled)
                activity.findViewById<View>(R.id.change_endpoint).performClick()
                editor = activity.findViewById(R.id.endpoint)
                editor.setText("https://changed.example.org")
                assertFalse(activity.findViewById<View>(R.id.save_endpoint).isEnabled)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertSame("Refresh must leave the unsaved editor visible", editor, activity.findViewById(R.id.endpoint))
            assertEquals("https://changed.example.org", editor.text.toString())
            assertTrue(activity.findViewById<View>(R.id.save_endpoint).isEnabled)
            if (expire) {
                activity.onBackPressed()
                assertTrue(activity.findViewById<View>(R.id.sign_in).isEnabled)
                assertTrue(activity.findViewById<View>(R.id.retry_session).isEnabled)
                assertEquals("owner@example.org", activity.findViewById<EditText>(R.id.email).text.toString())
                assertEquals("", activity.findViewById<EditText>(R.id.password).text.toString())
                return
            }
            if (back) {
                activity.onBackPressed()
                await { (app.session.state as? SessionState.Home)?.connection == CloudConnection.LIVE }
                assertTrue(activity.findViewById<View>(R.id.refresh).isEnabled)
                activity.findViewById<View>(R.id.change_endpoint).performClick()
                assertTrue(activity.findViewById<View>(R.id.save_endpoint).isEnabled)
                return
            }
            save.performClick()
            await { activity.findViewById<View>(R.id.sign_in) != null }
            assertEquals("https://changed.example.org/", (app.session.state as SessionState.Login).endpoint)
            assertEquals("", activity.findViewById<EditText>(R.id.password).text.toString())
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
            app.session.stopLive(); app.io.shutdownNow(); server.shutdown()
        }
    }

    private fun await(check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        }
        fail("Expected public Activity outcome did not arrive")
    }
}
