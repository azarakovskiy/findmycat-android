package com.findmycat.app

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
class AssociationRecoveryTest {
    private val file = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "recovery-${UUID.randomUUID()}")
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun store() = SecureStore(file) { key }
    private fun associations() = TrackerAssociations(store())
    private val milo = Device(7, "Milo", "000042", "🐈", null, null)

    @Test fun pendingRadioSurvivesRestartAndUnrelatedChangesUntilAnAuthoritativeSnapshotResolvesIt() {
        try {
            val first = associations()
            first.putPending("account", "000042", "RADIO")
            first.put("account", 8, "OTHER")
            first.remove("account", 8)
            first.reconcile("account", emptyList())
            assertTrue(associations().isAssociated("account", "RADIO"))
            assertNull(associations().get("other-account", 7))
            associations().reconcile("other-account", listOf(milo))
            assertNull(associations().get("other-account", 7))
            associations().reconcile("account", listOf(milo))
            assertEquals("RADIO", associations().get("account", 7))
            associations().remove("account", 7)
            assertFalse(associations().isAssociated("account", "RADIO"))
        } finally { file.delete() }
    }

    @Test fun acceptedPostWithFailedReloadRetainsTheRadioUntilALaterCloudSnapshotResolvesIt() {
        val server = okhttp3.mockwebserver.MockWebServer()
        val sessionFile = File(file.parentFile, "session-${UUID.randomUUID()}")
        val session = CloudSession(SecureStore(sessionFile) { key }, allowLoopback = true)
        var accepted = false
        var failReload = true
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val response = okhttp3.mockwebserver.MockResponse()
                if (request.method == "POST" && request.path == "/api/devices") {
                    accepted = true
                    return response.setResponseCode(204)
                }
                return when (request.path) {
                    "/api/session" -> response.setBody("""{"id":3}""")
                        .addHeader("Set-Cookie", "JSESSIONID=pending; Path=/api; HttpOnly")
                    "/api/devices" -> if (accepted && failReload) response.setResponseCode(503)
                        else response.setBody(if (accepted) """[{"id":7,"name":"Milo","uniqueId":"000042"}]""" else "[]")
                    "/api/positions" -> response.setBody("[]")
                    else -> response.setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            session.configure(server.url("/").toString())
            assertTrue(session.login("owner@example.org", "local-only") is SessionState.Home)
            val scope = session.accountScope()!!
            val afterPost = session.saveDevice(null, "Milo", "000042", "🐈") as SessionState.Home
            assertTrue(session.mutationAccepted)
            assertTrue(afterPost.message!!.contains("Cloud reload failed"))
            associations().putPending(scope, "000042", "RADIO")
            associations().reconcile(scope, afterPost.devices)
            assertTrue(associations().isAssociated(scope, "RADIO"))
            assertNull(associations().get(scope, 7))
            failReload = false
            val recovered = session.refresh() as SessionState.Home
            associations().reconcile(scope, recovered.devices)
            assertEquals("RADIO", associations().get(scope, 7))
        } finally { session.stopLive(); server.shutdown(); file.delete(); sessionFile.delete() }
    }

    @Test fun authoritativeRemovalMakesAnOrphanedRadioSelectableAgainWithoutChangingOtherAccounts() {
        val radio = ScriptedTrackerRadio()
        val flow = NearbyWorkflow(radio, ControlledRadioClock(), associations(), "account", null)
        try {
            associations().put("account", 7, "RADIO")
            associations().put("other-account", 7, "OTHER")
            associations().reconcile("account", emptyList())
            flow.resume()
            radio.advertise("RADIO", TrackerServices.TRANSFER, -55)
            assertEquals(listOf("RADIO"), flow.state.discoveries.map { it.radioId })
            assertTrue(flow.select("RADIO"))
            assertEquals("OTHER", associations().get("other-account", 7))
        } finally { flow.close(); file.delete() }
    }

    @Test fun versionOneRecordsRemainValidAndUnchangedSnapshotsDoNotRewriteCiphertext() {
        try {
            store().write("""{"version":1,"scopes":{"account":{"7":"RADIO"}}}""")
            val before = file.readBytes()
            associations().reconcile("account", listOf(milo))
            associations().put("account", 7, "RADIO")
            associations().remove("account", 8)
            assertArrayEquals(before, file.readBytes())
            associations().putPending("account", "000043", "NEW")
            assertEquals("RADIO", associations().get("account", 7))
            assertTrue(associations().isAssociated("account", "NEW"))
        } finally { file.delete() }
    }

    @Test fun explicitResetReleasesAnAbandonedPendingRadioAndPreservesOtherAccounts() {
        val radio = ScriptedTrackerRadio()
        val flow = NearbyWorkflow(radio, ControlledRadioClock(), associations(), "account", 7)
        try {
            associations().putPending("account", milo.uniqueId, "RADIO")
            associations().putPending("other-account", "pending-elsewhere", "OTHER-PENDING")
            associations().put("other-account", 7, "OTHER")
            // The accepted creation was deleted or renamed by another client before recovery.
            associations().reconcile("account", listOf(Device(7, "Milo", "changed", "🐈", null, null)))
            assertTrue(associations().isAssociated("account", "RADIO"))
            associations().clear("account")
            assertFalse(associations().isAssociated("account", "RADIO"))
            assertEquals("OTHER", associations().get("other-account", 7))
            assertTrue(associations().isAssociated("other-account", "OTHER-PENDING"))
            flow.resume()
            radio.advertise("RADIO", TrackerServices.TRANSFER, -55)
            assertEquals(listOf("RADIO"), flow.state.discoveries.map { it.radioId })
            assertTrue(flow.select("RADIO"))
            assertEquals("RADIO", associations().get("account", 7))
        } finally { flow.close(); file.delete() }
    }
}
