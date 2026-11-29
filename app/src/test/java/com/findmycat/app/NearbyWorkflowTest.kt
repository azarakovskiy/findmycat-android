package com.findmycat.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Scripted transport checks. These do not exercise a native radio or tracker firmware. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NearbyWorkflowTest {
    private val clock = ControlledRadioClock()
    private val radio = ScriptedTrackerRadio()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val context: android.content.Context = RuntimeEnvironment.getApplication()
    private val file = File(context.noBackupFilesDir, "ble-${UUID.randomUUID()}")
    private fun associations() = TrackerAssociations(SecureStore(file) { key })
    private val flows = mutableListOf<NearbyWorkflow>()
    private fun workflow(deviceId: Long? = null, selected: (String) -> Unit = {}) =
        NearbyWorkflow(radio, clock, associations(), "https://cloud.example/|account=3", deviceId, selected).also { flows.add(it) }
    @After fun cleanup() { flows.forEach { it.close() }; file.delete() }

    @Test fun discoveryUsesBothServicesAndUpdatesDuplicatesBeforeExpiry() {
        val flow = workflow()
        flow.resume()
        assertEquals(setOf(UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E"),
            UUID.fromString("2E938FD0-6A61-11ED-A1EB-0242AC120002")), radio.services)
        radio.advertise("A", TrackerServices.TRANSFER, -72)
        clock.advance(4_000)
        radio.advertise("A", TrackerServices.TRANSFER, -51)
        radio.advertise("B", TrackerServices.QORVO, -65)
        radio.advertise("C", UUID.randomUUID(), -30)
        assertEquals(listOf("A", "B"), flow.state.discoveries.map { it.radioId })
        assertEquals(-51, flow.state.discoveries.first().rssi)
        clock.advance(4_500)
        assertEquals(2, flow.state.discoveries.size)
        clock.advance(500)
        assertTrue(flow.state.discoveries.isEmpty())
        flow.close()
        assertFalse(radio.scanning)
        assertEquals(0, clock.pending)
    }

    @Test fun selectingNewRadioReturnsOnlyLocalIdentityAndReleasesScan() {
        var selected: String? = null
        val flow = workflow(selected = { selected = it })
        flow.resume()
        radio.advertise("AA:BB:CC:DD:EE:FF", TrackerServices.TRANSFER, -59)
        assertTrue(flow.select("AA:BB:CC:DD:EE:FF"))
        assertEquals("AA:BB:CC:DD:EE:FF", selected)
        assertFalse(radio.scanning)
        assertTrue(radio.links.isEmpty())
        assertNull(associations().get("https://cloud.example/|account=3", 7))
        flow.resume() // Returning from an unsaved add form resumes scanning, not an unassociated finder.
        assertEquals(NearbyPhase.SCANNING, flow.state.phase)
        assertTrue(radio.links.isEmpty())
        flow.close()
    }

    @Test fun existingDeviceAssociationWaitsForServiceAndNotificationReadiness() {
        val flow = workflow(7)
        flow.resume()
        radio.advertise("A", TrackerServices.QORVO, -56)
        assertTrue(flow.select("A"))
        assertFalse(radio.scanning)
        assertEquals("A", associations().get("https://cloud.example/|account=3", 7))
        val link = radio.links.single()
        assertEquals(NearbyPhase.CONNECTING, flow.state.phase)
        assertTrue(link.operations.isEmpty())
        clock.advance(500)
        assertTrue(link.operations.isEmpty())
        link.listener.connected()
        assertEquals(NearbyPhase.DISCOVERING, flow.state.phase)
        assertEquals(listOf("discover"), link.operations)
        clock.advance(500)
        assertEquals(listOf("discover"), link.operations)
        link.listener.servicesDiscovered()
        assertEquals(NearbyPhase.SUBSCRIBING, flow.state.phase)
        assertEquals(listOf("discover", "subscribe"), link.operations)
        link.listener.rssi(-22) // Unsolicited data cannot turn a connection into a ready finder.
        assertNull(flow.state.rssi)
        clock.advance(500)
        assertEquals(listOf("discover", "subscribe"), link.operations)
        link.listener.notificationsReady()
        assertEquals(NearbyPhase.READY, flow.state.phase)
        assertEquals(listOf("discover", "subscribe", "rssi"), link.operations)
        link.listener.rssi(-61)
        assertEquals(-61, flow.state.rssi)
        assertFalse(flow.state.stale)
    }

    @Test fun pollsSeriallyAndMarksReadingStaleAfterThreeSeconds() {
        val flow = workflow(7)
        flow.resume(); radio.advertise("A", TrackerServices.TRANSFER, -50); flow.select("A")
        val link = radio.links.single()
        link.ready(); link.listener.rssi(-64)
        clock.advance(499)
        assertEquals(1, link.operations.count { it == "rssi" })
        clock.advance(1)
        assertEquals(2, link.operations.count { it == "rssi" })
        clock.advance(2_000) // The outstanding read must not overlap another read.
        assertEquals(2, link.operations.count { it == "rssi" })
        assertEquals(-64, flow.state.rssi)
        clock.advance(500)
        assertTrue(flow.state.stale)
        assertNull(flow.state.rssi)
        link.listener.rssi(-58)
        assertFalse(flow.state.stale)
        assertEquals(-58, flow.state.rssi)
        clock.advance(500)
        link.listener.rssi(127) // Bluetooth's unknown sentinel is not a real reading.
        assertEquals(-58, flow.state.rssi)
        clock.advance(3_000)
        assertTrue(flow.state.stale)
        assertNull(flow.state.rssi)
    }

    @Test fun cancelAndPauseReleaseResourcesAndRejectLateCallbacks() {
        val flow = workflow(7)
        flow.resume(); radio.advertise("A", TrackerServices.TRANSFER, -40); flow.select("A")
        val first = radio.links.single()
        first.ready(); first.listener.rssi(-41)
        flow.pause()
        assertTrue(first.closed)
        assertFalse(radio.scanning)
        assertEquals(0, clock.pending)
        first.listener.rssi(-20); first.listener.disconnected()
        assertEquals(NearbyPhase.PAUSED, flow.state.phase)
        assertNull(flow.state.rssi)
        flow.resume() // Resume uses the scoped saved association, not a backend uniqueId hash.
        assertEquals(2, radio.links.size)
        first.listener.connected()
        assertEquals(NearbyPhase.CONNECTING, flow.state.phase)
        val second = radio.links.last()
        flow.close(); flow.close(); flow.resume()
        second.ready(); second.listener.rssi(-25)
        assertTrue(second.closed)
        assertEquals(0, clock.pending)
        assertEquals(NearbyPhase.CLOSED, flow.state.phase)
        assertNull(flow.state.rssi)
    }

    @Test fun discoveryExcludesAssociatedDevicesButAllowsExplicitReplacement() {
        val scope = "https://cloud.example/|account=3"
        associations().put(scope, 8, "OTHER")
        associations().put(scope, 7, "OLD")
        val add = workflow()
        add.resume()
        radio.advertise("OTHER", TrackerServices.TRANSFER, -40)
        radio.advertise("OLD", TrackerServices.TRANSFER, -42)
        assertTrue(add.state.discoveries.isEmpty())
        add.close()
        val find = workflow(7)
        find.resume()
        assertEquals("OLD", find.state.radioId)
        find.scan()
        radio.advertise("OTHER", TrackerServices.TRANSFER, -40)
        radio.advertise("NEW", TrackerServices.QORVO, -46)
        assertEquals(listOf("NEW"), find.state.discoveries.map { it.radioId })
        assertFalse(find.select("OTHER"))
        assertTrue(find.select("NEW"))
        assertEquals("NEW", associations().get(scope, 7))
        assertFalse(associations().isAssociated(scope, "OLD"))
        assertEquals("OTHER", associations().get(scope, 8))
    }

    @Test fun permissionAdapterAndScanFailuresRemainExplicitAndRetryable() {
        val flow = workflow()
        for (unavailable in listOf(RadioAvailability.PERMISSION_REQUIRED, RadioAvailability.DISABLED,
            RadioAvailability.UNAVAILABLE, RadioAvailability.LOCATION_DISABLED)) {
            flow.pause(); radio.available = unavailable; flow.resume()
            assertEquals(NearbyPhase.FAILED, flow.state.phase)
            assertEquals(unavailable, flow.state.availability)
            assertTrue(flow.state.message!!.contains("Cloud functions remain available"))
            assertFalse(radio.scanning)
            assertEquals(0, clock.pending)
        }
        radio.available = RadioAvailability.AVAILABLE
        flow.resume()
        assertEquals(NearbyPhase.SCANNING, flow.state.phase)
        radio.scanFailure!!.invoke("Scan failed. Retry.")
        assertEquals("Scan failed. Retry.", flow.state.message)
        assertFalse(radio.scanning)
        assertEquals(0, clock.pending)
        flow.resume()
        radio.available = RadioAvailability.DISABLED
        clock.advance(500)
        assertEquals(RadioAvailability.DISABLED, flow.state.availability)
        assertFalse(radio.scanning)
    }

    @Test fun connectionFailuresDisconnectsAndTimeoutsDoNotLeaveAReading() {
        val flow = workflow(7)
        flow.resume(); radio.advertise("A", TrackerServices.TRANSFER, -55); flow.select("A")
        val first = radio.links.single()
        first.ready(); first.listener.rssi(-63)
        first.listener.notification(byteArrayOf(0x01, 0x02, 0x30))
        first.listener.notification(ByteArray(0))
        assertEquals(-63, flow.state.rssi) // Unknown firmware messages never become ranging or signal data.
        first.listener.disconnected()
        assertEquals(NearbyPhase.DISCONNECTED, flow.state.phase)
        assertNull(flow.state.rssi)
        assertTrue(first.closed)
        assertEquals(0, clock.pending)
        flow.pause(); flow.resume()
        val second = radio.links.last()
        second.listener.failed("Notification setup failed.")
        assertEquals(NearbyPhase.FAILED, flow.state.phase)
        assertTrue(second.closed)
        flow.resume()
        clock.advance(15_000)
        assertEquals(NearbyPhase.FAILED, flow.state.phase)
        assertTrue(flow.state.message!!.contains("timed out"))
        assertTrue(radio.links.last().closed)
        assertEquals(0, clock.pending)
    }

    @Test fun stalledDiscoverySubscriptionAndRssiReleaseTheirConnections() {
        associations().put("https://cloud.example/|account=3", 7, "A")
        val flow = workflow(7)
        flow.resume()
        radio.links.last().listener.connected()
        clock.advance(10_000)
        assertEquals(NearbyPhase.FAILED, flow.state.phase)
        assertTrue(flow.state.message!!.contains("service discovery timed out"))
        assertTrue(radio.links.last().closed)
        flow.resume()
        radio.links.last().listener.connected()
        radio.links.last().listener.servicesDiscovered()
        clock.advance(10_000)
        assertEquals(NearbyPhase.FAILED, flow.state.phase)
        assertTrue(flow.state.message!!.contains("notification setup timed out"))
        assertTrue(radio.links.last().closed)
        flow.resume()
        radio.links.last().ready()
        clock.advance(10_000)
        assertEquals(NearbyPhase.FAILED, flow.state.phase)
        assertTrue(flow.state.message!!.contains("signal reading timed out"))
        assertTrue(radio.links.last().closed)
        assertEquals(0, clock.pending)
    }

    @Test fun expiredDiscoveriesCannotBeSelectedAndLateScanCallbacksCannotReviveThem() {
        val flow = workflow()
        flow.resume(); radio.advertise("A", TrackerServices.TRANSFER, -50)
        clock.advance(5_000)
        assertFalse(flow.select("A"))
        flow.pause()
        radio.advertise("B", TrackerServices.QORVO, -40)
        assertTrue(flow.state.discoveries.isEmpty())
        assertEquals(0, clock.pending)
    }
}

internal class ControlledRadioClock : RadioClock {
    private data class Task(val due: Long, val action: () -> Unit, var cancelled: Boolean = false)
    private val tasks = mutableListOf<Task>()
    private var time = 0L
    override fun now() = time
    override fun after(delayMs: Long, action: () -> Unit): RadioCancellation {
        val task = Task(time + delayMs, action)
        tasks.add(task)
        return RadioCancellation { task.cancelled = true }
    }
    val pending get() = tasks.count { !it.cancelled }
    fun advance(ms: Long) {
        val end = time + ms
        while (true) {
            val task = tasks.filter { !it.cancelled && it.due <= end }.minByOrNull { it.due } ?: break
            tasks.remove(task); time = task.due; task.action()
        }
        time = end
    }
}

internal class ScriptedTrackerRadio : TrackerRadio {
    var available = RadioAvailability.AVAILABLE
    var services: Set<UUID> = emptySet()
    var scanning = false
    private var discovery: ((RadioAdvertisement) -> Unit)? = null
    var scanFailure: ((String) -> Unit)? = null
    val links = mutableListOf<Link>()
    override fun availability() = available
    override fun startScan(services: Set<UUID>, discovered: (RadioAdvertisement) -> Unit, failed: (String) -> Unit) {
        this.services = services; discovery = discovered; scanFailure = failed; scanning = true
    }
    override fun stopScan() { scanning = false }
    override fun connect(radioId: String, listener: TrackerRadio.Listener): TrackerRadio.Link =
        Link(listener).also { links.add(it) }
    fun advertise(id: String, service: UUID, rssi: Int) {
        discovery?.invoke(RadioAdvertisement(id, "Nearby tracker", setOf(service), rssi))
    }
    class Link(val listener: TrackerRadio.Listener) : TrackerRadio.Link {
        val operations = mutableListOf<String>()
        var closed = false
        override fun discoverServices() { operations.add("discover") }
        override fun subscribe() { operations.add("subscribe") }
        override fun readRssi() { operations.add("rssi") }
        override fun close() { closed = true }
        fun ready() { listener.connected(); listener.servicesDiscovered(); listener.notificationsReady() }
    }
}
