package com.findmycat.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.view.View
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mapsforge.map.android.view.MapView
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 28], application = TileCacheTestApp::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewportRasterTest {
    @get:Rule val runtimeFailures = RuntimeThreadFailures()

    @Test(timeout = 60000) @Config(qualifiers = "w2560dp-h1600dp-land-mdpi")
    fun largeHomeRetainsEveryRasterInterior() = viewport(2560, 1600)

    @Test(timeout = 60000) @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun smallHomeRetainsEveryRasterInterior() = viewport(640, 360)

    @Test(timeout = 60000) @Config(qualifiers = "w2560dp-h1600dp-land-mdpi")
    fun largeFailedRefreshRetainsEveryRasterInteriorWithoutRepeatedWork() = viewport(2560, 1600, false)

    private fun viewport(width: Int, height: Int, fresh: Boolean = true) {
        val tile = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val png = java.io.ByteArrayOutputStream().apply { tile.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        tile.recycle()
        val paths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val failing = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths.add(request.path!!)
                assertEquals("FindMyCat/0.1 (com.findmycat.app; https://github.com/azarakovskiy/findmycat-android)", request.getHeader("User-Agent"))
                assertNull(request.getHeader("Cookie")); assertNull(request.getHeader("Authorization"))
                if (failing.get()) return MockResponse().setResponseCode(503)
                if (request.getHeader("If-None-Match") != null) {
                    assertEquals("\"green\"", request.getHeader("If-None-Match"))
                    return MockResponse().setResponseCode(304).addHeader("Cache-Control", "max-age=0")
                }
                return MockResponse().addHeader("Content-Type", "image/png").addHeader("Cache-Control", if (fresh) "max-age=604800" else "max-age=0")
                    .addHeader("ETag", "\"green\"").setBody(okio.Buffer().write(png))
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as TileCacheTestApp
        app.tileOrigin = server.url("/").toString().trimEnd('/')
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        val home = HomeView(controller.get(), app, Bundle().apply { putDouble("zoom", 5.0); putBoolean("fitted", true) }, {}, {})
        controller.get().setContentView(home)
        home.update(SessionState.Home(3, emptyList(), emptyList()))
        home.resume()
        val map = home.findViewById<MapView>(R.id.tracker_map)
        var currentWidth = width
        var currentHeight = height
        fun draw(): Bitmap {
            shadowOf(Looper.getMainLooper()).idle()
            home.measure(View.MeasureSpec.makeMeasureSpec(currentWidth, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(currentHeight, View.MeasureSpec.EXACTLY))
            home.layout(0, 0, currentWidth, currentHeight)
            map.layerManager.redrawLayers()
            val image = Bitmap.createBitmap(map.width, map.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            try { map.draw(canvas) }
            catch (failure: Throwable) { image.recycle(); throw failure }
            finally { canvas.setBitmap(null) }
            return image
        }
        fun settled(stage: String) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var stable = 0
            var last = -1
            while (stable < 15 && System.nanoTime() < end) {
                draw().recycle()
                val count = app.tileClient.cache!!.requestCount()
                val idle = app.tileClient.dispatcher.runningCallsCount() + app.tileClient.dispatcher.queuedCallsCount() == 0
                stable = if (idle && count > 0 && count == last) stable + 1 else 0
                last = count
                Thread.sleep(30)
            }
            assertTrue("HTTP/decode work must settle at $stage", stable >= 15)
            val image = draw()
            try {
                val dir = File("build/viewport-raster").apply { mkdirs() }
                File(dir, "api${android.os.Build.VERSION.SDK_INT}-${width}-${fresh}-${stage}.png").outputStream().use {
                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                var samples = 0
                var missing = 0
                // Dense samples cross every tile interior across the entire map. Exclude only native overlays.
                for (y in 8 until image.height step 16) for (x in 8 until image.width step 16) {
                    if (y >= image.height - 48 && (x < 200 || x >= image.width - 80)) continue
                    samples++
                    if (image.getPixel(x, y) != Color.GREEN) missing++
                }
                val capacity = (map.layerManager.layers[0] as org.mapsforge.map.layer.TileLayer<*>).tileCache.capacity
                val frame = map.frameBuffer.dimension
                val bound = (frame.width / 256 + 2) * (frame.height / 256 + 2)
                println("RASTER sdk=${android.os.Build.VERSION.SDK_INT} home=${currentWidth}x$currentHeight map=${map.width}x${map.height} frame=$frame stage=$stage fresh=$fresh samples=$samples missing=$missing capacity=$capacity bound=$bound network=${server.requestCount} paths=${paths.size} http=${app.tileClient.cache!!.requestCount()} hits=${app.tileClient.cache!!.hitCount()}")
                assertTrue(samples > 100)
                assertEquals("All raster interior samples must retain real green PNG pixels at $stage", 0, missing)
                assertTrue("Decoded capacity must be bounded to the current renderer frame", capacity in 1..bound)
            } finally { image.recycle() }
        }
        try {
            settled("initial")
            val first = app.tileClient.cache!!.requestCount()
            assertEquals(paths.size, server.requestCount)
            repeat(20) { draw().recycle(); Thread.sleep(30) }
            settled("redrawn")
            assertEquals("Repeated redraw must not repeat HTTP/decode work", first, app.tileClient.cache!!.requestCount())
            home.pause(); home.resume()
            settled("resumed")
            assertEquals("Foreground uses fresh bodies or one conditional request per tile", paths.size * if (fresh) 1 else 2, server.requestCount)
            assertTrue("Foreground decode work is bounded to one frame", app.tileClient.cache!!.requestCount() <= 2 * first)
            if (!fresh) {
                failing.set(true)
                val before = app.tileClient.cache!!.requestCount()
                app.clock = app.clock.plusSeconds(61)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
                settled("failed-refresh")
                assertEquals("One failed refresh per render tile", before + first, app.tileClient.cache!!.requestCount())
                repeat(20) { draw().recycle(); Thread.sleep(30) }
                settled("failed-redraw")
                assertEquals("Failed refresh must stay throttled", before + first, app.tileClient.cache!!.requestCount())
            } else {
                currentWidth = if (width == 640) 2560 else 640
                currentHeight = if (height == 360) 1600 else 360
                val before = app.tileClient.cache!!.requestCount()
                settled("resized")
                assertTrue("Resize work must stay bounded to one large render frame", app.tileClient.cache!!.requestCount() <= before + 196)
                val resized = app.tileClient.cache!!.requestCount()
                repeat(20) { draw().recycle(); Thread.sleep(30) }
                settled("resize-redraw")
                assertEquals(resized, app.tileClient.cache!!.requestCount())
                currentWidth = width; currentHeight = height
                settled("resize-return")
                assertTrue("Return resize must not decode continuously", app.tileClient.cache!!.requestCount() <= resized + 196)
            }
        } finally {
            home.close(); controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown()
        }
    }
}
