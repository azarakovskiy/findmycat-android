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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class TileCacheTestApp : SessionTestApp() {
    @Volatile var clock = java.time.Instant.now()
    override fun now() = clock
    override fun geocode(latitude: Double, longitude: Double): String? = null
    fun recreateAtPlatformBoundary() = TileCacheTestApp().also { it.attachBaseContext(baseContext); it.onCreate() }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 28], application = TileCacheTestApp::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TileCacheRuntimeTest {
    @get:Rule val runtimeFailures = RuntimeThreadFailures()

    @Test(timeout = 60000) fun expiredRetainedTileRevalidatesAnd304PixelsSurviveHomeRecreation() {
        val requests = LinkedBlockingQueue<RecordedRequest>()
        val png = png(Color.GREEN)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                return if (request.getHeader("If-None-Match") == "\"green\"") {
                    MockResponse().setResponseCode(304).addHeader("Cache-Control", "max-age=604800")
                } else MockResponse().addHeader("Content-Type", "image/png")
                    .addHeader("Cache-Control", "max-age=1").addHeader("ETag", "\"green\"")
                    .addHeader("Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT")
                    .setBody(okio.Buffer().write(png))
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as TileCacheTestApp
        app.tileOrigin = server.url("/").toString().trimEnd('/')
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        var home = home(controller.get(), app)
        try {
            awaitPixel(home, Color.GREEN)
            val first = requests.poll(5, TimeUnit.SECONDS)!!
            assertEquals("/0/0/0.png", first.path)
            assertIdentified(first)
            redraw(home)
            assertNull("Fresh tile must not use the network", requests.poll(100, TimeUnit.MILLISECONDS))
            home.pause()
            // Real HTTP time boundary. OkHttp uses the JVM wall clock, not Robolectric's uptime.
            Thread.sleep(2100)
            home.resume()
            redraw(home)
            val conditional = requests.poll(5, TimeUnit.SECONDS)
            assertNotNull("Expired retained pixels must cause a conditional request", conditional)
            assertEquals("\"green\"", conditional!!.getHeader("If-None-Match"))
            assertIdentified(conditional)
            awaitHttpIdle(app)
            awaitPixel(home, Color.GREEN)
            home.close()
            home = home(controller.get(), app)
            awaitPixel(home, Color.GREEN)
            assertNull("304 must refresh persistent HTTP metadata and retain the PNG", requests.poll(300, TimeUnit.MILLISECONDS))
            println("CACHE RECEIPT: fresh reuse; expired ETag request; real 304; recreated green raster")
        } finally {
            home.close(); controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown()
        }
    }

    @Test(timeout = 60000) fun lastModifiedRevalidationReplacesChangedPixelsAndRetainsThemOnServerError() {
        val requests = LinkedBlockingQueue<RecordedRequest>()
        val phase = java.util.concurrent.atomic.AtomicInteger(0)
        val modified = "Wed, 21 Oct 2015 07:28:00 GMT"
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                return when (phase.get()) {
                    0 -> MockResponse().addHeader("Content-Type", "image/png")
                        .addHeader("Cache-Control", "max-age=0").addHeader("Last-Modified", modified)
                        .setBody(okio.Buffer().write(png(Color.GREEN)))
                    1 -> MockResponse().setResponseCode(304).addHeader("Cache-Control", "max-age=0")
                    2 -> MockResponse().addHeader("Content-Type", "image/png")
                        .addHeader("Cache-Control", "max-age=0").addHeader("ETag", "\"blue\"")
                        .setBody(okio.Buffer().write(png(Color.BLUE)))
                    else -> MockResponse().setResponseCode(503)
                }
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as TileCacheTestApp
        app.tileOrigin = server.url("/").toString().trimEnd('/')
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        val home = home(controller.get(), app)
        try {
            awaitPixel(home, Color.GREEN)
            requests.poll(5, TimeUnit.SECONDS)!!
            phase.set(1)
            home.pause(); home.resume(); redraw(home)
            val unchanged = requests.poll(5, TimeUnit.SECONDS)!!
            assertEquals(modified, unchanged.getHeader("If-Modified-Since"))
            assertNull(unchanged.getHeader("If-None-Match"))
            assertIdentified(unchanged)
            awaitHttpIdle(app)
            awaitPixel(home, Color.GREEN)
            phase.set(2)
            app.clock = app.clock.plusSeconds(61)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
            redraw(home)
            val changed = requests.poll(5, TimeUnit.SECONDS)!!
            assertEquals(modified, changed.getHeader("If-Modified-Since"))
            awaitPixel(home, Color.BLUE)
            phase.set(3)
            home.pause(); home.resume(); redraw(home)
            val failed = requests.poll(5, TimeUnit.SECONDS)!!
            assertEquals("\"blue\"", failed.getHeader("If-None-Match"))
            assertIdentified(failed)
            awaitHttpIdle(app)
            assertEquals(Color.BLUE, redraw(home))
            home.pause()
            val count = server.requestCount
            repeat(5) { redraw(home) }
            assertNull(requests.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(count, server.requestCount)
            println("CACHE RECEIPT: Last-Modified; real 304; changed blue PNG; HTTP503 retains blue; paused quiet")
        } finally { home.close(); controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown() }
    }

    @Test(timeout = 60000) fun absentFreshnessUsesSevenDaysAcrossHttpCacheReopen() =
        headerFreshnessAcrossReopen(false)

    @Test(timeout = 60000) fun explicitExpiresIsHonoredAcrossHttpCacheReopen() =
        headerFreshnessAcrossReopen(true)

    private fun headerFreshnessAcrossReopen(explicitExpires: Boolean) {
        val requests = LinkedBlockingQueue<RecordedRequest>()
        val server = MockWebServer()
        val date = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        fun httpDate(value: java.time.Instant) = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(value.atZone(java.time.ZoneOffset.UTC))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                if (request.getHeader("If-None-Match") != null) return MockResponse().setResponseCode(304)
                    .addHeader("Date", httpDate(java.time.Instant.now())).addHeader("Cache-Control", "max-age=604800")
                return MockResponse().addHeader("Content-Type", "image/png")
                    .addHeader("Date", httpDate(date)).addHeader("ETag", "\"aged\"")
                    // Server-controlled age puts the cached response two seconds before its expiry.
                    .addHeader("Age", if (explicitExpires) "86398" else "604798")
                    .apply { if (explicitExpires) addHeader("Expires", httpDate(date.plusSeconds(86400))) }
                    .setBody(okio.Buffer().write(png(Color.MAGENTA)))
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as TileCacheTestApp
        app.tileOrigin = server.url("/").toString().trimEnd('/')
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        var home = home(controller.get(), app)
        var reopened: TileCacheTestApp? = null
        try {
            awaitPixel(home, Color.MAGENTA)
            awaitHttpIdle(app)
            assertIdentified(requests.poll(5, TimeUnit.SECONDS)!!)
            home.pause(); home.resume(); redraw(home)
            awaitHttpIdle(app)
            assertNull("Unexpired HTTP response must be reused", requests.poll(100, TimeUnit.MILLISECONDS))
            home.close()
            app.tileClient.cache!!.close()
            // Reopen through a fresh Application and OkHttp Cache. No app-private metadata access.
            reopened = app.recreateAtPlatformBoundary()
            assertEquals(app.cacheDir, reopened.cacheDir)
            reopened.tileOrigin = app.tileOrigin
            Thread.sleep(2200)
            home = home(controller.get(), reopened)
            val conditional = requests.poll(5, TimeUnit.SECONDS)!!
            assertEquals("\"aged\"", conditional.getHeader("If-None-Match"))
            assertIdentified(conditional)
            awaitPixel(home, Color.MAGENTA)
            awaitHttpIdle(reopened)
            println("CACHE RECEIPT: ${if (explicitExpires) "Expires/Age" else "seven-day fallback/Age"}; cache close/reopen; persisted validator; real304 magenta raster")
        } finally {
            home.close(); controller.pause().stop().destroy(); app.io.shutdownNow()
            reopened?.io?.shutdownNow(); reopened?.tileClient?.cache?.close(); server.shutdown()
        }
    }

    @Test(timeout = 60000) fun backgroundCancelsDelayedRevalidationWithoutReplacingRetainedPixels() {
        val requests = LinkedBlockingQueue<RecordedRequest>()
        val release = java.util.concurrent.CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                if (request.getHeader("If-None-Match") != null) {
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().addHeader("Content-Type", "image/png").setBody(okio.Buffer().write(png(Color.RED)))
                }
                return MockResponse().addHeader("Content-Type", "image/png").addHeader("ETag", "\"green\"")
                    .addHeader("Cache-Control", "max-age=0").setBody(okio.Buffer().write(png(Color.GREEN)))
            }
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as TileCacheTestApp
        app.tileOrigin = server.url("/").toString().trimEnd('/')
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        val home = home(controller.get(), app)
        try {
            awaitPixel(home, Color.GREEN)
            requests.poll(5, TimeUnit.SECONDS)!!
            home.pause(); home.resume(); redraw(home)
            assertIdentified(requests.poll(5, TimeUnit.SECONDS)!!)
            home.pause()
            awaitHttpIdle(app)
            release.countDown()
            repeat(10) { assertEquals(Color.GREEN, redraw(home)); Thread.sleep(10) }
            home.close()
            assertNull(requests.poll(300, TimeUnit.MILLISECONDS))
            println("CACHE RECEIPT: delayed conditional GET canceled; no late red pixels; no background requests")
        } finally {
            release.countDown(); home.close(); controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown()
        }
    }

    @Test(timeout = 60000) fun serverNoCacheAndNoStoreAreNotReplacedByTheFallback() {
        val app = RuntimeEnvironment.getApplication() as TileCacheTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        try {
            listOf("no-cache", "no-store").forEach { directive ->
                val requests = LinkedBlockingQueue<RecordedRequest>()
                val server = MockWebServer()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.add(request)
                        return if (request.getHeader("If-None-Match") != null) MockResponse().setResponseCode(304)
                            .addHeader("Cache-Control", directive)
                        else MockResponse().addHeader("Content-Type", "image/png").addHeader("Cache-Control", directive)
                            .addHeader("ETag", "\"green\"").setBody(okio.Buffer().write(png(Color.GREEN)))
                    }
                }
                server.start()
                app.tileOrigin = server.url("/").toString().trimEnd('/')
                var home = home(controller.get(), app)
                try {
                    awaitPixel(home, Color.GREEN)
                    awaitHttpIdle(app)
                    requests.poll(5, TimeUnit.SECONDS)!!
                    home.close()
                    home = home(controller.get(), app)
                    awaitPixel(home, Color.GREEN)
                    val repeated = requests.poll(5, TimeUnit.SECONDS)!!
                    assertEquals(if (directive == "no-cache") "\"green\"" else null, repeated.getHeader("If-None-Match"))
                    assertIdentified(repeated)
                    awaitHttpIdle(app)
                    println("CACHE RECEIPT: $directive honored on recreated Home")
                } finally { home.close(); server.shutdown() }
            }
        } finally { controller.pause().stop().destroy(); app.io.shutdownNow() }
    }

    private fun awaitHttpIdle(app: FindMyCatApp) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (app.tileClient.dispatcher.runningCallsCount() + app.tileClient.dispatcher.queuedCallsCount() > 0 && System.nanoTime() < end) Thread.sleep(10)
        assertEquals(0, app.tileClient.dispatcher.runningCallsCount() + app.tileClient.dispatcher.queuedCallsCount())
    }

    private fun home(activity: MainActivity, app: FindMyCatApp): HomeView {
        val saved = Bundle().apply { putDouble("zoom", 0.0) }
        return HomeView(activity, app, saved, {}, {}).also {
            activity.setContentView(it)
            it.resume()
            it.update(SessionState.Home(3, emptyList(), emptyList()))
            it.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY))
            it.layout(0, 0, 400, 360)
        }
    }

    private fun png(color: Int): ByteArray {
        val tile = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try {
            java.io.ByteArrayOutputStream().apply { tile.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        } finally { tile.recycle() }
    }

    private fun redraw(home: HomeView): Int {
        shadowOf(Looper.getMainLooper()).idle()
        val map = home.findViewById<MapView>(R.id.tracker_map)
        map.layerManager.redrawLayers()
        val image = Bitmap.createBitmap(map.width, map.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        return try {
            map.draw(canvas)
            image.getPixel(image.width / 2, image.height / 2)
        } finally { canvas.setBitmap(null); image.recycle() }
    }

    private fun awaitPixel(home: HomeView, color: Int) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            if (redraw(home) == color) return
            Thread.sleep(10)
        } while (System.nanoTime() < end)
        fail("Home must render actual tile color $color")
    }

    private fun assertIdentified(request: RecordedRequest) {
        println("TILE REQUEST ${request.requestLine}\n${request.headers}")
        assertEquals("FindMyCat/0.1 (com.findmycat.app; https://github.com/azarakovskiy/findmycat-android)", request.getHeader("User-Agent"))
        assertNull(request.getHeader("Cookie"))
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Pragma"))
        assertFalse(request.getHeader("Cache-Control").orEmpty().contains("no-cache"))
    }
}
