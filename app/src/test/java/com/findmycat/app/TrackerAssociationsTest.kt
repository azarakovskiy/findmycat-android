package com.findmycat.app

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrackerAssociationsTest {
    private val context: android.content.Context = RuntimeEnvironment.getApplication()
    private val file = File(context.noBackupFilesDir, "associations-${UUID.randomUUID()}")
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun store() = SecureStore(file) { key }
    private fun associations() = TrackerAssociations(store())
    @After fun cleanup() { file.delete() }

    @Test fun persistsByExactAccountScopeAndDeviceIdAndKeepsOtherAccountsSeparate() {
        val first = associations()
        first.put("https://one.example/|account=3", 7, "AA:BB:CC:DD:EE:FF")
        first.put("https://one.example/|account=4", 7, "11:22:33:44:55:66")
        first.put("https://two.example/|account=3", 7, "22:33:44:55:66:77")
        val restarted = associations()
        assertEquals("AA:BB:CC:DD:EE:FF", restarted.get("https://one.example/|account=3", 7))
        assertEquals("11:22:33:44:55:66", restarted.get("https://one.example/|account=4", 7))
        assertEquals("22:33:44:55:66:77", restarted.get("https://two.example/|account=3", 7))
        assertNull(restarted.get("https://one.example/|account=3", 8))
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("one.example"))
    }

    @Test fun replacingAndRemovingAssociationsNeverChangesAnotherDevice() {
        val scope = "account 3 at endpoint one"
        val first = associations()
        first.put(scope, 7, "OLD")
        first.put(scope, 8, "OTHER")
        first.put(scope, 7, "NEW")
        assertEquals("NEW", associations().get(scope, 7))
        assertFalse(first.isAssociated(scope, "OLD"))
        assertThrows(IllegalArgumentException::class.java) { first.put(scope, 7, "OTHER") }
        assertEquals("NEW", first.get(scope, 7))
        first.remove(scope, 7)
        assertNull(associations().get(scope, 7))
        assertEquals("OTHER", associations().get(scope, 8))
        first.remove(scope, 7) // Deletion cleanup is idempotent.
    }

    @Test fun corruptEncryptedStorageFailsClosedRatherThanLosingExistingAssociations() {
        associations().put("scope", 7, "RADIO")
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertThrows(Exception::class.java) { associations().get("scope", 7) }
        assertThrows(Exception::class.java) { associations().put("scope", 8, "NEW") }
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun damagedAssociationStorageBlocksDiscoveryAndReportsCloudStillAvailable() {
        store().write("{bad storage}")
        val radio = ScriptedTrackerRadio()
        val clock = ControlledRadioClock()
        val flow = NearbyWorkflow(radio, clock, associations(), "scope", null)
        flow.resume()
        assertEquals(NearbyPhase.FAILED, flow.state.phase)
        assertTrue(flow.state.message!!.contains("Cloud functions remain available"))
        assertFalse(radio.scanning)
        assertEquals(0, clock.pending)
        flow.close()
    }
}
