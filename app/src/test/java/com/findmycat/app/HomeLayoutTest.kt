package com.findmycat.app

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mapsforge.map.android.view.MapView
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HomeTestApp::class, qualifiers = "w640dp-h360dp-land-mdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class HomeLayoutTest {
    @get:org.junit.Rule val runtimeFailures = RuntimeThreadFailures()
    @Test(timeout = 60000) fun landscapeOpenDrawerKeepsUsableMap() = checkLayout(640, 360, 1f)
    @Test(timeout = 60000) fun smallWindowUsesContentSizeInsteadOfDisplaySize() = checkLayout(400, 300, 1f)
    @Test(timeout = 60000) fun largeTextAndLongErrorsRemainScrollableWithUsableMap() = checkLayout(400, 360, 2f)

    private fun checkLayout(width: Int, height: Int, fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val app = RuntimeEnvironment.getApplication() as HomeTestApp
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        app.io.submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
        val home = HomeView(activity, app, null, {}, {})
        try {
            activity.setContentView(home)
            home.resume()
            val devices = (1L..12L).map { Device(it, "Tracker with a long name $it", "000$it", "🐈", "offline", null) }
            home.update(SessionState.Home(3, devices, listOf(Position(9, 1, 51.5, -0.1, true, null, 50.0)),
                CloudConnection.ERROR, "Cannot reload cloud data. Known data may be stale. Refresh to retry. ".repeat(5)))
            layout(home, width, height)
            val map = home.findViewById<MapView>(R.id.tracker_map)
            println("LAYOUT content=${width}x$height font=$fontScale map=${map.width}x${map.height}")
            assertTrue("An open drawer needs at least 120dp of map", map.height >= 120)
            assertTrue(map.bottom <= height)
            val camera = map.model.mapViewPosition.mapPosition
            val controls = listOf(R.id.refresh, R.id.change_endpoint, R.id.user_location, R.id.map_notices, R.id.drawer_toggle)
            controls.forEach { id ->
                val control = home.findViewById<TextView>(id)
                assertTrue("Control $id needs a touch target", control.height >= 48)
                assertTrue("Control $id text must fit", control.layout.height <= control.height - control.compoundPaddingTop - control.compoundPaddingBottom)
                reveal(control, home, width, height)
            }
            val attribution = descendants(home).filterIsInstance<TextView>().single { it.text.toString() == "© OpenStreetMap contributors" }
            reveal(attribution, home, width, height)
            val attributionBounds = Rect()
            assertTrue(attribution.getGlobalVisibleRect(attributionBounds))
            assertEquals("Full attribution must remain visible", attribution.height, attributionBounds.height())
            val status = descendants(home).filterIsInstance<TextView>().single { it.text.startsWith("Live updates unavailable") }
            assertTrue(status.layout.height <= status.height - status.compoundPaddingTop - status.compoundPaddingBottom)
            status.requestRectangleOnScreen(Rect(0, 0, status.width, 48), true)
            layout(home, width, height)
            status.requestRectangleOnScreen(Rect(0, status.height - 48, status.width, status.height), true)
            layout(home, width, height)
            val rows = home.findViewById<ViewGroup>(R.id.device_rows)
            val last = rows.getChildAt(rows.childCount - 1) as TextView
            reveal(last, home, width, height)
            last.performClick()
            layout(home, width, height)
            assertTrue((home.findViewById<ViewGroup>(R.id.device_rows).getChildAt(11) as TextView).text.contains("Selected: Tracker with a long name 12"))
            home.findViewById<View>(R.id.drawer_toggle).performClick()
            layout(home, width, height)
            assertTrue(map.height >= 120)
            home.findViewById<View>(R.id.drawer_toggle).performClick()
            layout(home, width, height)
            assertEquals("Layout and drawer changes must preserve the camera", camera, map.model.mapViewPosition.mapPosition)
            assertTrue(map.height >= 120)
        } finally { home.close(); controller.pause().stop().destroy(); app.io.shutdownNow() }
    }

    private fun reveal(view: View, home: HomeView, width: Int, height: Int) {
        view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
        layout(home, width, height)
        val visible = Rect()
        assertTrue("${view.javaClass.simpleName} must be reachable", view.getGlobalVisibleRect(visible))
        assertTrue("Reachable content must be inside the window", visible.top >= 0 && visible.bottom <= height)
        assertTrue("${(view as? TextView)?.text} needs a readable viewport: view=${view.height} visible=$visible", visible.height() >= minOf(view.height, 48))
    }
    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
