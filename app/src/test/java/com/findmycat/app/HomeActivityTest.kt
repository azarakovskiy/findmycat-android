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

import org.mapsforge.core.model.LatLong
import org.mapsforge.map.android.view.MapView
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class HomeTestApp : SessionTestApp() {
    var geocodeGate: java.util.concurrent.CountDownLatch? = null
    override fun geocode(latitude: Double, longitude: Double): String? {
        check(Looper.myLooper() != Looper.getMainLooper())
        geocodeGate?.await(5, TimeUnit.SECONDS)
        return if (latitude == 51.5) "London, England" else null
    }
    override fun now(): java.time.Instant = java.time.Instant.parse("2026-01-01T12:00:00Z")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HomeTestApp::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class HomeActivityTest {
    @get:org.junit.Rule val runtimeFailures = RuntimeThreadFailures()
    @Test(timeout = 60000)
    @Config(sdk = [26, 28])
    fun optionalDataUsesFiveBatteryLevelsSafeEmojiTimesAndInitialBounds() {
        val server = MockWebServer()
        val batteries = listOf("0", "13", "38", "63", "88", "null", "-1", "101")
        val times = listOf("2026-01-01T11:59:30Z", "2026-01-01T11:58:00Z", "2026-01-01T11:00:00Z", "2025-12-30T12:00:00Z", "2027-01-01T12:00:00Z", "bad", "", "")
        val devices = batteries.indices.joinToString(",", "[", "]") { i ->
            """{"id":${i + 1},"name":"Cat $i","uniqueId":"00$i","lastUpdate":"${times[i]}","attributes":{"emoji":"${if (i == 0) "🐕" else "1"}"}}"""
        }
        val positions = batteries.indices.joinToString(",", "[", "]") { i ->
            """{"id":${i + 20},"deviceId":${i + 1},"valid":true,"latitude":${if (i < 2) 10 + i * 10 else if (i == 2) 90 else 999},"longitude":${20 + i * 10},"attributes":{"batteryLevel":${batteries[i]}}}"""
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
            assertEquals(listOf("🐕 Cat 0", "🐈 Cat 1", "🐈 Cat 2"), markers(map).map { it.contentDescription.toString() })
            assertEquals(listOf("🐕", "🐈", "🐈"), markers(map).map { it.text.toString() })
            activity.findViewById<ViewGroup>(R.id.device_rows).getChildAt(2).performClick()
            assertTrue(allTexts(activity.window.decorView).any { it.contains("Known coordinates: 90.0, 40.0") })
            map.layout(0, 0, 900, 600)
            assertTrue(map.boundingBox.contains(10.0, 20.0))
            assertTrue(map.boundingBox.contains(20.0, 30.0))
        } finally { controller.pause().stop().destroy(); app.session.stopLive(); app.io.shutdownNow(); server.shutdown() }
    }

    @Test(timeout = 60000) fun mapDrawerSelectionCameraAndDeniedLocationUseRealAccountUpdates() {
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
            val home = map.parent as View
            home.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY))
            home.layout(0, 0, 900, 1200)
            assertTrue("Expanded drawer must leave map height", map.height > 100)
            map.layout(0, 0, 900, 600)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, markers(map).size)
            assertEquals("🐈 Milo", markers(map).single().contentDescription)
            assertEquals(51.5, map.model.mapViewPosition.center.latitude, 0.01)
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
            shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            val locations = activity.getSystemService(android.location.LocationManager::class.java)
            shadowOf(locations).setProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER, true)
            activity.findViewById<View>(R.id.user_location).performClick()
            shadowOf(locations).simulateLocation(android.location.LocationManager.NETWORK_PROVIDER,
                android.location.Location(android.location.LocationManager.NETWORK_PROVIDER).apply { latitude = 41.0; longitude = 12.0; accuracy = 20f; time = System.currentTimeMillis() })
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue((0 until map.childCount).any { map.getChildAt(it).contentDescription == "Your approximate location" })
            map.model.mapViewPosition.setZoomLevel(6, false)
            map.setCenter(LatLong(40.0, 10.0))
            val cameraLatitude = map.model.mapViewPosition.center.latitude
            assertEquals(40.0, cameraLatitude, 0.000001)
            val socket = sockets.poll(5, TimeUnit.SECONDS)!!
            socket.send("""{"devices":[{"id":7,"name":"Milo updated","uniqueId":"000042"}],"positions":[{"id":11,"deviceId":7,"valid":true,"latitude":52.0,"longitude":1.0}]}""")
            await(activity) { it.any { text -> text.contains("Selected: Milo updated") } && it.any { text -> text.contains("Address unavailable") } }
            assertEquals(cameraLatitude, map.model.mapViewPosition.center.latitude, 0.000001)
            assertEquals(6, map.model.mapViewPosition.zoomLevel.toInt())
            // Authoritative refresh reorders rows. Selection must still identify device 7.
            devices = """[{"id":8,"name":"Luna","uniqueId":"8"},{"id":7,"name":"Milo reload","uniqueId":"000042"}]"""
            activity.findViewById<View>(R.id.refresh).performClick()
            await(activity) { it.any { text -> text.contains("Selected: Milo reload") } }
            assertEquals(8L, activity.findViewById<ViewGroup>(R.id.device_rows).getChildAt(0).tag)
            assertEquals(cameraLatitude, activity.findViewById<MapView>(R.id.tracker_map).model.mapViewPosition.center.latitude, 0.000001)
            await(activity) { it.contains("Live updates") }
            controller.pause().stop()
            assertTrue(shadowOf(locations).getLocationUpdateListeners().isEmpty())
            assertFalse((0 until map.childCount).any { map.getChildAt(it).contentDescription == "Your approximate location" })
            app.io.submit {}.get(5, TimeUnit.SECONDS)
            val count = server.requestCount
            Thread.sleep(1300)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(count, server.requestCount)
            devices = """[{"id":8,"name":"Luna returned","uniqueId":"8"}]"""
            socket.send("""{"devices":[{"id":7,"name":"Obsolete callback","uniqueId":"7"}]}""")
            controller.start().resume()
            await(activity) { it.contains("Live updates") && it.any { row -> row.contains("Luna returned") } }
            assertFalse(allTexts(activity.window.decorView).any { it.contains("Milo") || it.contains("Obsolete callback") })
            assertEquals(cameraLatitude, map.model.mapViewPosition.center.latitude, 0.000001)
            val saved = android.os.Bundle()
            controller.saveInstanceState(saved).pause().stop().destroy()
            val restarted = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume().visible()
            try {
                await(restarted.get()) { it.contains("Live updates") }
                val restoredMap = restarted.get().findViewById<MapView>(R.id.tracker_map)
                restoredMap.layout(0, 0, 900, 600)
                assertEquals(cameraLatitude, restoredMap.model.mapViewPosition.center.latitude, 0.000001)
                assertEquals(6, restoredMap.model.mapViewPosition.zoomLevel.toInt())
            } finally { restarted.pause().stop().destroy() }
        } finally { if (!activity.isDestroyed) controller.pause().stop().destroy(); app.session.stopLive(); app.io.shutdownNow(); server.shutdown() }
    }

    @Test(timeout = 60000) fun rasterTilesUseIdentifiedLocalHttpAndCacheWhileGeocodingCannotBlockRows() {
        val server = MockWebServer()
        val tiles = MockWebServer()
        val bitmap = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.ARGB_8888)
        val png = java.io.ByteArrayOutputStream().apply { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        tiles.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().addHeader("Content-Type", "image/png")
                .addHeader("Cache-Control", "max-age=604800").setBody(okio.Buffer().write(png))
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/session" -> MockResponse().setBody("""{"id":3}""").addHeader("Set-Cookie", "JSESSIONID=tiles; Path=/api; HttpOnly")
                "/api/devices" -> MockResponse().setBody("""[{"id":7,"name":"Tile cat","uniqueId":"007","attributes":{"emoji":"🐈"}}]""")
                "/api/positions" -> MockResponse().setBody("""[{"id":9,"deviceId":7,"valid":true,"latitude":51.5,"longitude":-0.1,"attributes":{"batteryLevel":50}}]""")
                "/api/socket" -> MockResponse().setResponseCode(503)
                else -> MockResponse().setResponseCode(404)
            }
        }
        tiles.start(); server.start()
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        app.tileOrigin = tiles.url("/").toString().trimEnd('/')
        app.geocodeGate = java.util.concurrent.CountDownLatch(1)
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
            await(activity) { it.any { row -> row.contains("Battery 50%") && row.contains("Address loading") } }
            val map = activity.findViewById<MapView>(R.id.tracker_map)
            map.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            map.layout(0, 0, 900, 600)
            val request = tiles.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("FindMyCat/0.1 (com.findmycat.app; https://github.com/azarakovskiy/findmycat-android)", request.getHeader("User-Agent"))
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Pragma"))
            assertFalse(request.getHeader("Cache-Control").orEmpty().contains("no-cache"))
            assertTrue(request.path!!.matches(Regex("/\\d+/\\d+/\\d+\\.png")))
            while (tiles.takeRequest(500, TimeUnit.MILLISECONDS) != null) { /* Let visible tile requests finish. */ }
            val count = tiles.requestCount
            activity.findViewById<View>(R.id.refresh).performClick()
            await(activity) { it.any { row -> row.contains("Tile cat") } && activity.findViewById<View>(R.id.refresh).isEnabled }
            Thread.sleep(600)
            assertEquals(count, tiles.requestCount)
            assertTrue(allTexts(activity.window.decorView).any { it.contains("© OpenStreetMap contributors") })
            app.geocodeGate!!.countDown()
            await(activity) { it.any { row -> row.contains("London, England") } }
            activity.findViewById<View>(R.id.map_notices).performClick()
            val menu = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            shadowOf(menu).clickOnItem(0)
            val notices = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(allTexts(notices.window!!.decorView).any { it.contains("Mapsforge 0.25.0") && it.contains("Source and relinking") })
            notices.dismiss()
            activity.findViewById<View>(R.id.map_notices).performClick()
            shadowOf(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1)
            val license = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(allTexts(license.window!!.decorView).any { it.contains("GNU LESSER GENERAL PUBLIC LICENSE") })
            license.dismiss()
        } finally {
            app.geocodeGate!!.countDown()
            controller.pause().stop().destroy(); app.session.stopLive(); app.io.shutdownNow()
            server.shutdown(); tiles.shutdown()
        }
    }

    private fun markers(map: MapView): List<TextView> = (0 until map.childCount).map { map.getChildAt(it) }
        .filterIsInstance<TextView>().filter { it.tag is Long }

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
