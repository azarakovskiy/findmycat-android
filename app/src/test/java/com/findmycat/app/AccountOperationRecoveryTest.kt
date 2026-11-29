package com.findmycat.app

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

class OperationRecoveryApp : SessionTestApp() {
    private val remoteKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    override fun createRemoteCommands(scope: String) = RemoteCommands(
        SecureStore(File(noBackupFilesDir, "operation-remote-${scope.hashCode()}")) { remoteKey }, allowLoopback = true)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = OperationRecoveryApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccountOperationRecoveryTest {
    @get:Rule val runtimeFailures = RuntimeThreadFailures()
    private val app get() = RuntimeEnvironment.getApplication() as OperationRecoveryApp

    @Test(timeout = 60000) fun acceptedDeleteCleansTheRadioEvenWhenItsActivityIsDestroyedBeforeTheResponse() {
        val cloud = CloudFixture()
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            cloud.login()
            val scope = app.session.accountScope()!!
            app.associations.put(scope, 7, "RADIO")
            controller.setup()
            val activity = controller.get()
            selectMilo(activity)
            remove(activity)
            assertTrue(cloud.deleteStarted.await(5, TimeUnit.SECONDS))
            controller.pause().stop().destroy()
            cloud.deleteGate.countDown()
            // Drain application I/O without running the destroyed Activity's view callback.
            app.io.submit {}.get(10, TimeUnit.SECONDS)
            assertNull(app.associations.get(scope, 7))
            val restarted = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                await { texts(restarted.get().window.decorView).contains("No trackers in this account.") }
                assertFalse(app.associations.isAssociated(scope, "RADIO"))
            } finally { restarted.pause().stop().destroy() }
        } finally {
            cloud.close()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
            app.session.stopLive(); app.io.shutdownNow()
        }
    }

    @Test(timeout = 60000) fun rejectedDeleteStaysVisibleWhileTheNextSocketIsConnecting() = mutationNotice(false)
    @Test(timeout = 60000) fun acceptedDeleteReloadWarningStaysVisibleWhileTheNextSocketIsConnecting() = mutationNotice(true)

    private fun mutationNotice(accepted: Boolean) {
        val cloud = CloudFixture().apply { rejectDelete = !accepted; failReload = accepted; deleteGate.countDown() }
        cloud.login()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            selectMilo(activity)
            remove(activity)
            val outcome = if (accepted) "Cloud reload failed" else "Could not confirm the device change"
            await { texts(activity.window.decorView).any { it.contains(outcome) } }
            // The server holds every socket handshake. Connection status changes independently.
            await { texts(activity.window.decorView).any { it.contains("Connecting to live updates") } }
            assertTrue(texts(activity.window.decorView).any { it.contains(outcome) })
            if (accepted) assertTrue(texts(activity.window.decorView).any { it.contains("Cloud accepted") })
        } finally { controller.pause().stop().destroy(); cloud.close(); app.session.stopLive(); app.io.shutdownNow() }
    }

    @Test(timeout = 60000) fun expiredCookieActionValidatesTheSessionAndOffersSignIn() = expiredAction(false)
    @Test(timeout = 60000) fun expiredCookieActionShowsSetupWhenSecureStorageFailsDuringRecovery() = expiredAction(true)

    @Test(timeout = 60000) fun associationResetRequiresConfirmationAndDoesNotChangeCloudDevices() {
        val cloud = CloudFixture()
        cloud.login()
        val scope = app.session.accountScope()!!
        app.associations.putPending(scope, "deleted-before-reload", "RADIO")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { activity.findViewById<View>(R.id.reset_associations)?.isEnabled == true }
            activity.findViewById<View>(R.id.reset_associations).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(app.associations.isAssociated(scope, "RADIO"))
            activity.findViewById<View>(R.id.reset_associations).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            await { texts(activity.window.decorView).any { it.contains("Bluetooth associations cleared") } }
            assertFalse(app.associations.isAssociated(scope, "RADIO"))
            assertEquals(listOf(7L), (app.session.state as SessionState.Home).devices.map { it.id })
            assertFalse(cloud.requests.any { it.startsWith("DELETE ") || it.startsWith("PUT ") || it == "POST /api/devices" })
        } finally { controller.pause().stop().destroy(); cloud.close(); app.session.stopLive(); app.io.shutdownNow() }
    }

    private fun expiredAction(storageFailure: Boolean) {
        val cloud = CloudFixture().apply { shortCookie = true }
        cloud.login()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            await { activity.findViewById<View>(R.id.add_tracker)?.isEnabled == true }
            await { app.session.accountScope() == null }
            app.storageAvailable = !storageFailure
            activity.findViewById<View>(R.id.add_tracker).performClick()
            await { activity.findViewById<View>(if (storageFailure) R.id.save_endpoint else R.id.sign_in) != null }
            assertNull(activity.findViewById<View>(R.id.tracker_map))
            assertTrue(texts(activity.window.decorView).any {
                it.contains(if (storageFailure) "Secure storage is unavailable" else "Your session expired")
            })
        } finally { controller.pause().stop().destroy(); cloud.close(); app.session.stopLive(); app.io.shutdownNow() }
    }

    @Test(timeout = 60000) fun remoteRequestCompletedInBackgroundShowsItsFinalAcceptanceOnReturnAndRecreation() {
        val cloud = CloudFixture()
        val remote = MockWebServer()
        val messageStarted = CountDownLatch(1)
        val messageGate = CountDownLatch(1)
        remote.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST") {
                    messageStarted.countDown()
                    check(messageGate.await(10, TimeUnit.SECONDS))
                    return MockResponse().setBody("""{"success":true}""")
                }
                return MockResponse().setBody("""{"success":true,"data":[{"id":42,"name":"000042"}]}""")
            }
        }
        remote.start()
        cloud.login()
        val scope = app.session.accountScope()!!
        app.createRemoteCommands(scope).configure(RemoteCommands.Config(remote.url("/").toString(), "9", "local-only"))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            selectMilo(activity)
            activity.findViewById<View>(R.id.ping_tracker).performClick()
            assertTrue(messageStarted.await(5, TimeUnit.SECONDS))
            controller.pause().stop()
            messageGate.countDown()
            app.io.submit {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            controller.start().resume()
            await { texts(activity.window.decorView).contains("Ping request accepted. Tracker receipt is not confirmed.") }
            assertFalse(texts(activity.window.decorView).any { it.contains("Sending ping") })
            controller.pause().stop().destroy()
            val restarted = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                await { texts(restarted.get().window.decorView).contains("Ping request accepted. Tracker receipt is not confirmed.") }
            } finally { restarted.pause().stop().destroy() }
        } finally {
            messageGate.countDown()
            if (!activity.isDestroyed) controller.pause().stop().destroy()
            cloud.close(); app.session.stopLive(); app.io.shutdownNow(); remote.shutdown()
        }
    }

    private inner class CloudFixture {
        private val server = MockWebServer()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val deleteGate = CountDownLatch(1)
        val deleteStarted = CountDownLatch(1)
        private val socketGate = CountDownLatch(1)
        @Volatile var rejectDelete = false
        @Volatile var failReload = false
        @Volatile var shortCookie = false
        @Volatile private var deleted = false
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add("${request.method} ${request.path}")
                    if (request.method == "DELETE") {
                        deleteStarted.countDown()
                        check(deleteGate.await(10, TimeUnit.SECONDS))
                        if (rejectDelete) return MockResponse().setResponseCode(503)
                        deleted = true
                        return MockResponse().setResponseCode(204)
                    }
                    return when (request.path) {
                        "/api/session" -> when {
                            request.method == "POST" -> MockResponse().setBody("""{"id":3}""")
                                .addHeader("Set-Cookie", "JSESSIONID=operation; Path=/api; HttpOnly" + if (shortCookie) "; Max-Age=3" else "")
                            request.getHeader("Cookie") == null -> MockResponse().setResponseCode(401)
                            else -> MockResponse().setBody("""{"id":3}""")
                        }
                        "/api/devices" -> if (deleted && failReload) MockResponse().setResponseCode(503)
                            else MockResponse().setBody(if (deleted) "[]" else """[{"id":7,"name":"Milo","uniqueId":"000042"}]""")
                        "/api/positions" -> MockResponse().setBody("[]")
                        "/api/socket" -> { socketGate.await(30, TimeUnit.SECONDS); MockResponse().setResponseCode(503) }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
        }
        fun login() {
            app.session.configure(server.url("/").toString())
            assertTrue(app.session.login("owner@example.org", "local-only") is SessionState.Home)
        }
        fun close() { deleteGate.countDown(); socketGate.countDown(); server.shutdown() }
    }

    private fun selectMilo(activity: MainActivity) {
        await { activity.findViewById<View>(R.id.add_tracker)?.isEnabled == true }
        activity.findViewById<ViewGroup>(R.id.device_rows).getChildAt(0).performClick()
        await { activity.findViewById<View>(R.id.remove_tracker)?.isEnabled == true }
    }
    private fun remove(activity: MainActivity) {
        activity.findViewById<View>(R.id.remove_tracker).performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        // Native dialog buttons dispatch through a Handler before the application I/O operation starts.
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun await(check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        }
        fail("The expected account operation state did not arrive")
    }
    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
