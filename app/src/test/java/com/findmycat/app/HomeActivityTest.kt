package com.findmycat.app

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class HomeTestApp : SessionTestApp() {
    override fun createTileProvider(): MapTileProviderBase = MapTileProviderBasic(this).apply { setUseDataConnection(false) }
    override fun geocode(latitude: Double, longitude: Double): String? {
        check(Looper.myLooper() != Looper.getMainLooper())
        return if (latitude == 51.5) "London, England" else null
    }
    override fun now(): java.time.Instant = java.time.Instant.parse("2026-01-01T12:00:00Z")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HomeTestApp::class)
class HomeActivityTest {
    @Test fun optionalDataUsesFiveBatteryLevelsSafeEmojiTimesAndInitialBounds() {
        val server = MockWebServer()
        val batteries = listOf("0", "13", "38", "63", "88", "null", "-1", "101")
        val times = listOf("2026-01-01T11:59:30Z", "2026-01-01T11:58:00Z", "2026-01-01T11:00:00Z", "2025-12-30T12:00:00Z", "2027-01-01T12:00:00Z", "bad", "", "")
        val devices = batteries.indices.joinToString(",", "[", "]") { i ->
            """{"id":${i + 1},"name":"Cat $i","uniqueId":"00$i","lastUpdate":"${times[i]}","attributes":{"emoji":"${if (i == 0) "🐈" else "1"}"}}"""
        }
        val positions = batteries.indices.joinToString(",", "[", "]") { i ->
            """{"id":${i + 20},"deviceId":${i + 1},"valid":true,"latitude":${if (i < 2) 10 + i * 10 else 999},"longitude":${20 + i * 10},"attributes":{"batteryLevel":${batteries[i]}}}"""
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/session" -> MockResponse().setBody("""{"id":3}""").addHeader("Set-Cookie", "JSESSIONID=optional; Path=/api; HttpOnly")
                "/api/devices" -> MockResponse().setBody(devices)
                "/api/positions" -> MockResponse().setBody(positions)
                "/api/socket" -> MockResponse().setResponseCode(503)
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await(activity) { it.contains("Cloud setup") }
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity) { it.contains("Sign in") }
            activity.findViewById<EditText>(R.id.email).setText("owner@example.org")
            activity.findViewById<EditText>(R.id.password).setText("test")
            activity.findViewById<View>(R.id.sign_in).performClick()
            await(activity) { it.any { row -> row.contains("Cat 7") } }
            val rows = allTexts(activity.findViewById(R.id.device_rows))
            listOf("Battery 0% [▱▱▱▱]", "Battery 13% [▰▱▱▱]", "Battery 38% [▰▰▱▱]", "Battery 63% [▰▰▰▱]", "Battery 88% [▰▰▰▰]").forEach { expected -> assertTrue(expected, rows.any { it.contains(expected) }) }
            assertEquals(3, rows.count { it.contains("Battery unavailable") })
            listOf("Last seen just now", "Last seen 2 min ago", "Last seen 1 h ago (stale)", "Last seen 2 days ago (stale)", "Last seen unavailable (future time)").forEach { expected -> assertTrue(expected, rows.any { it.contains(expected) }) }
            val map = activity.findViewById<MapView>(R.id.tracker_map)
            assertEquals(listOf("🐈 Cat 0", "🐈 Cat 1"), map.overlays.filterIsInstance<Marker>().map { it.title })
            map.layout(0, 0, 900, 600)
            assertTrue(map.boundingBox.contains(10.0, 20.0))
            assertTrue(map.boundingBox.contains(20.0, 30.0))
        } finally { controller.pause().stop().destroy(); app.session.stopLive(); app.io.shutdownNow(); server.shutdown() }
    }

    @Test fun mapDrawerSelectionCameraAndDeniedLocationUseRealAccountUpdates() {
        val server = MockWebServer()
        val sockets = LinkedBlockingQueue<WebSocket>()
        var devices = """[{"id":7,"name":"Milo","uniqueId":"000042","attributes":{"emoji":"🐈"},"status":"offline","lastUpdate":"bad-time"},{"id":8,"name":"Luna","uniqueId":"8","attributes":{"emoji":"not emoji"}}]"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/session" -> MockResponse().setBody("""{"id":3}""").addHeader("Set-Cookie", "JSESSIONID=ui; Path=/api; HttpOnly")
                "/api/devices" -> MockResponse().setBody(devices)
                "/api/positions" -> MockResponse().setBody("""[{"id":9,"deviceId":7,"valid":true,"latitude":51.5,"longitude":-0.1,"attributes":{"batteryLevel":25}},{"id":10,"deviceId":8,"valid":false,"latitude":900,"longitude":0,"attributes":{"batteryLevel":101}}]""")
                "/api/socket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await(activity) { it.contains("Cloud setup") }
            activity.findViewById<EditText>(R.id.endpoint).setText(server.url("/").toString())
            activity.findViewById<View>(R.id.save_endpoint).performClick()
            await(activity) { it.contains("Sign in") }
            activity.findViewById<EditText>(R.id.email).setText("owner@example.org")
            activity.findViewById<EditText>(R.id.password).setText("test")
            activity.findViewById<View>(R.id.sign_in).performClick()
            await(activity) { it.any { text -> text.contains("London, England") } && it.contains("Live updates") }
            val map = activity.findViewById<MapView>(R.id.tracker_map)
            map.layout(0, 0, 900, 600)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, map.overlays.filterIsInstance<Marker>().size)
            assertEquals("🐈 Milo", map.overlays.filterIsInstance<Marker>().single().title)
            assertEquals(51.5, map.mapCenter.latitude, 0.01)
            assertTrue(allTexts(activity.window.decorView).any { it.contains("Battery 25%") })
            assertTrue(allTexts(activity.window.decorView).any { it.contains("Battery unavailable") })
            assertTrue(allTexts(activity.window.decorView).any { it.contains("Last seen unavailable") })
            activity.findViewById<View>(R.id.drawer_toggle).performClick()
            assertTrue(map.isShown)
            val rows = activity.findViewById<ViewGroup>(R.id.device_rows)
            rows.getChildAt(0).performClick()
            assertTrue(allTexts(rows).any { it.contains("Selected: Milo") })
            activity.findViewById<View>(R.id.user_location).performClick()
            activity.onRequestPermissionsResult(20, arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION), intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
            await(activity) { it.any { text -> text.contains("Location permission denied") } }
            map.controller.setZoom(6.0)
            map.controller.setCenter(GeoPoint(40.0, 10.0))
            val cameraLatitude = map.mapCenter.latitude
            assertEquals(40.0, cameraLatitude, 0.03) // osmdroid rounds to map pixels at this zoom.
            val socket = sockets.poll(5, TimeUnit.SECONDS)!!
            socket.send("""{"devices":[{"id":7,"name":"Milo updated","uniqueId":"000042"}],"positions":[{"id":11,"deviceId":7,"valid":true,"latitude":52.0,"longitude":1.0}]}""")
            await(activity) { it.any { text -> text.contains("Selected: Milo updated") } && it.any { text -> text.contains("Address unavailable") } }
            assertEquals(cameraLatitude, map.mapCenter.latitude, 0.000001)
            assertEquals(6.0, map.zoomLevelDouble, 0.01)
            // Authoritative refresh reorders rows. Selection must still identify device 7.
            devices = """[{"id":8,"name":"Luna","uniqueId":"8"},{"id":7,"name":"Milo reload","uniqueId":"000042"}]"""
            activity.findViewById<View>(R.id.refresh).performClick()
            await(activity) { it.any { text -> text.contains("Selected: Milo reload") } }
            assertEquals(8L, activity.findViewById<ViewGroup>(R.id.device_rows).getChildAt(0).tag)
            assertEquals(cameraLatitude, activity.findViewById<MapView>(R.id.tracker_map).mapCenter.latitude, 0.000001)
            await(activity) { it.contains("Live updates") }
            controller.pause().stop()
            app.io.submit {}.get(5, TimeUnit.SECONDS)
            val count = server.requestCount
            Thread.sleep(1300)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(count, server.requestCount)
        } finally { controller.destroy(); app.session.stopLive(); app.io.shutdownNow(); server.shutdown() }
    }

    private fun allTexts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { allTexts(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun await(activity: MainActivity, predicate: (List<String>) -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate(allTexts(activity.window.decorView))) return
            Thread.sleep(10)
        }
        fail("Missing Home state; shown: ${allTexts(activity.window.decorView)}")
    }
}
