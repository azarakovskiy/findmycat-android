package com.findmycat.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 28], application = HomeTestApp::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapRuntimeTest {
    @get:Rule val runtimeFailures = RuntimeThreadFailures()

    @Test(timeout = 60000)
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun immediateMapDisposalDoesNotRaceTheDrawingThread() {
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        try {
            repeat(40) {
                val home = HomeView(controller.get(), app, null, {}, {})
                controller.get().setContentView(home)
                home.resume()
                layout(home, 640, 360)
                home.close()
            }
        } finally { controller.pause().stop().destroy(); app.io.shutdownNow() }
    }

    @Test(timeout = 60000) fun localRasterFramesSurviveResizeBackgroundAndDisposal() {
        val tile = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val png = try {
            java.io.ByteArrayOutputStream().apply { tile.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        } finally { tile.recycle() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().addHeader("Content-Type", "image/png")
                .addHeader("Cache-Control", "max-age=604800").setBody(okio.Buffer().write(png))
        }
        server.start()
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        app.tileOrigin = server.url("/").toString().trimEnd('/')
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        try {
            repeat(12) { cycle ->
                val home = HomeView(activity, app, null, {}, {})
                activity.setContentView(home)
                try {
                    home.resume()
                    home.update(SessionState.Home(3, emptyList(), emptyList()))
                    layout(home, 640, 360)
                    val map = home.findViewById<MapView>(R.id.tracker_map)
                    val image = Bitmap.createBitmap(map.width, map.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(image)
                    try {
                        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        do {
                            shadowOf(Looper.getMainLooper()).idle()
                            map.draw(canvas)
                            if (image.getPixel(image.width / 2, image.height / 2) == Color.GREEN) break
                            Thread.sleep(10)
                        } while (System.nanoTime() < end)
                        assertEquals("Cycle $cycle must draw actual local tile pixels", Color.GREEN, image.getPixel(image.width / 2, image.height / 2))
                    } finally { canvas.setBitmap(null); image.recycle() }
                    home.pause(); home.resume()
                    layout(home, 400, 300)
                    map.model.mapViewPosition.setZoomLevel(3, false)
                    val resized = Bitmap.createBitmap(map.width, map.height, Bitmap.Config.ARGB_8888)
                    val resizedCanvas = Canvas(resized)
                    try { map.draw(resizedCanvas) }
                    finally { resizedCanvas.setBitmap(null); resized.recycle() }
                } finally { home.close() }
            }
            assertTrue(server.requestCount > 0)
        } finally { controller.pause().stop().destroy(); app.io.shutdownNow(); server.shutdown() }
    }

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }
}
