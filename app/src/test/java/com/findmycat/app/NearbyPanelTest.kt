package com.findmycat.app

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Android Views with the approved scripted transport. This is not physical-radio evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FindMyCatApp::class)
class NearbyPanelTest {
    private val controller = Robolectric.buildActivity(Activity::class.java).setup()
    private val activity = controller.get()
    private val app = RuntimeEnvironment.getApplication() as FindMyCatApp
    private val radio = ScriptedTrackerRadio()
    private val clock = ControlledRadioClock()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val file = File(app.noBackupFilesDir, "panel-associations-${UUID.randomUUID()}")
    private val associations = TrackerAssociations(SecureStore(file) { key })
    private var panel: NearbyPanel? = null
    private fun panel(device: Device? = null, selected: (String) -> Unit = {}, close: () -> Unit = {}): NearbyPanel =
        NearbyPanel(activity, app, "endpoint/account3", device, selected, close, associations, radio, clock).also {
            panel = it; activity.setContentView(it)
        }
    @After fun cleanup() {
        panel?.close(); controller.pause().stop().destroy(); app.io.shutdownNow(); file.delete()
    }
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun text(panel: NearbyPanel) = views(panel).filterIsInstance<TextView>().joinToString("\n") { it.text }
    private fun button(panel: NearbyPanel, label: String) = views(panel).filterIsInstance<Button>()
        .single { it.visibility == View.VISIBLE && it.text.toString() == label }

    @Test fun scanToAddReturnsRadioWithoutInventingBackendIdentity() {
        var selected: String? = null
        val panel = panel(selected = { selected = it })
        panel.resume()
        radio.advertise("AA:BB:CC:DD:EE:FF", TrackerServices.QORVO, -62)
        val row = views(panel).filterIsInstance<Button>().single { it.text.contains("AA:BB:CC:DD:EE:FF") }
        row.performClick()
        assertEquals("AA:BB:CC:DD:EE:FF", selected)
        assertNull(associations.get("endpoint/account3", 7))
        assertFalse(radio.scanning)
        assertTrue(text(panel).contains("Precise ranging unavailable"))
    }

    @Test fun existingDeviceFindShowsOnlyCurrentRssiAndCancelClosesConnection() {
        val device = Device(7, "Milo", "000042", "🐈", null, null)
        var closed = false
        val panel = panel(device, close = { closed = true })
        panel.resume()
        radio.advertise("A", TrackerServices.TRANSFER, -50)
        views(panel).filterIsInstance<Button>().single { it.text.contains("Radio A") }.performClick()
        assertEquals("A", associations.get("endpoint/account3", 7))
        assertEquals("000042", device.uniqueId)
        val link = radio.links.single()
        assertFalse(text(panel).contains("Signal strength: -50 dBm")) // Scan RSSI is not a connected reading.
        link.ready(); link.listener.rssi(-66)
        assertTrue(text(panel).contains("Signal strength: -66 dBm"))
        clock.advance(3_000)
        assertTrue(text(panel).contains("unavailable or stale"))
        assertFalse(text(panel).contains("Signal strength: -66 dBm"))
        button(panel, "Cancel Find").performClick()
        assertTrue(closed)
        assertTrue(link.closed)
        assertEquals(0, clock.pending)
        link.listener.rssi(-20)
        assertFalse(text(panel).contains("Signal strength: -20 dBm"))
    }

    @Test fun permissionDenialAndMissingHardwareLeaveCloseAndRetryUsable() {
        radio.available = RadioAvailability.PERMISSION_REQUIRED
        var closed = false
        val panel = panel(close = { closed = true })
        panel.resume()
        panel.permissionResult() // Denial does not force another permission prompt or leave a scan running.
        assertTrue(text(panel).contains("Cloud functions remain available"))
        assertFalse(radio.scanning)
        assertEquals(View.VISIBLE, button(panel, "Grant Bluetooth and Location permission").visibility)
        radio.available = RadioAvailability.UNAVAILABLE
        panel.pause(); panel.resume()
        assertTrue(text(panel).contains("Bluetooth LE is unavailable"))
        button(panel, "Close nearby trackers").performClick()
        assertTrue(closed)
        assertEquals(0, clock.pending)
    }

    @Test fun permissionGrantRestartsOnlyTheForegroundWorkflow() {
        radio.available = RadioAvailability.PERMISSION_REQUIRED
        val panel = panel()
        panel.resume()
        panel.pause()
        radio.available = RadioAvailability.AVAILABLE
        panel.permissionResult()
        assertFalse(radio.scanning)
        panel.resume()
        assertTrue(radio.scanning)
        panel.pause()
        assertFalse(radio.scanning)
        assertEquals(0, clock.pending)
    }
}
