package com.findmycat.app

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = SessionTestApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceActivityTest {
    @get:Rule val runtimeFailures = RuntimeThreadFailures()

    @Test(timeout = 60000) fun ownerCanCreateEditAndConfirmRemovalThroughTheActivity() {
        workflow(false)
    }

    @Test(timeout = 60000) fun rejectedSaveKeepsInputAndCancelDoesNotMutateTheAccount() {
        workflow(true)
    }

    private fun workflow(reject: Boolean) {
        val writes = CopyOnWriteArrayList<RecordedRequest>()
        var devices = "[]"
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method in listOf("POST", "PUT", "DELETE") && request.path != "/api/session") {
                    writes.add(request)
                    if (reject) return MockResponse().setResponseCode(503)
                    devices = if (request.method == "DELETE") "[]" else JSONArray().put(JSONObject(request.body.clone().readUtf8()).put("id", 7)).toString()
                    return MockResponse().setResponseCode(204)
                }
                return when (request.path) {
                    "/api/session" -> MockResponse().setBody("""{"id":3}""").addHeader("Set-Cookie", "JSESSIONID=ui; Path=/api; HttpOnly")
                    "/api/devices" -> MockResponse().setBody(devices)
                    "/api/positions" -> MockResponse().setBody("[]")
                    "/api/socket" -> MockResponse().setResponseCode(503)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as SessionTestApp
        app.session.configure(server.url("/").toString())
        assertTrue(app.session.login("owner@example.org", "local-only") is SessionState.Home)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { activity.findViewById<View>(R.id.add_tracker) != null }
            activity.findViewById<View>(R.id.add_tracker).performClick()
            val scan = ShadowAlertDialog.getLatestAlertDialog()
            scan.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val form = ShadowAlertDialog.getLatestAlertDialog()
            form.findViewById<EditText>(R.id.tracker_name).setText("Milo")
            form.findViewById<EditText>(R.id.tracker_unique_id).setText("000042")
            form.findViewById<EditText>(R.id.tracker_emoji).setText("🐈")
            form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            if (reject) {
                await { form.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled }
                assertTrue(form.isShowing)
                assertEquals("Milo", form.findViewById<EditText>(R.id.tracker_name).text.toString())
                assertTrue(form.findViewById<TextView>(R.id.tracker_form_error).text.isNotBlank())
                form.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                assertEquals(1, writes.size)
                assertTrue(texts(activity.window.decorView).any { it.contains("No trackers") })
                return
            }
            await { !form.isShowing && texts(activity.window.decorView).any { it.contains("Milo") } }
            val create = writes.single()
            assertEquals("POST", create.method)
            assertEquals("/api/devices", create.path)
            assertEquals("000042", JSONObject(create.body.clone().readUtf8()).getString("uniqueId"))
            assertEquals("JSESSIONID=ui", create.getHeader("Cookie"))
            activity.findViewById<ViewGroup>(R.id.device_rows).getChildAt(0).performClick()
            activity.findViewById<View>(R.id.edit_tracker).performClick()
            val edit = ShadowAlertDialog.getLatestAlertDialog()
            assertEquals("000042", edit.findViewById<EditText>(R.id.tracker_unique_id).text.toString())
            edit.findViewById<EditText>(R.id.tracker_name).setText("Milo home")
            edit.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { !edit.isShowing && texts(activity.window.decorView).any { it.contains("Milo home") } }
            assertEquals("PUT", writes[1].method)
            assertEquals("/api/devices/7", writes[1].path)
            activity.findViewById<View>(R.id.remove_tracker).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertEquals(2, writes.size)
            activity.findViewById<View>(R.id.remove_tracker).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { texts(activity.window.decorView).any { it.contains("No trackers") } }
            assertEquals("DELETE", writes[2].method)
            assertEquals("/api/devices/7", writes[2].path)
        } finally {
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
        fail("The expected public UI state did not arrive")
    }
    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
