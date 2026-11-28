package com.findmycat.app

import android.app.Activity
import android.os.Looper
import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FindMyCatApp::class)
class RemoteSettingsPanelTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var file: File
    private lateinit var app: FindMyCatApp
    @Before fun start() {
        app = RuntimeEnvironment.getApplication() as FindMyCatApp
        file = File(app.noBackupFilesDir, "remote-panel-test")
        file.delete()
    }
    @After fun stop() { app.io.shutdownNow(); file.delete() }
    private fun newCommands() = RemoteCommands(SecureStore(file) { key })
    private fun views(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun input(panel: View, label: String) = views(panel).filterIsInstance<EditText>()
        .single { it.contentDescription == label }
    private fun save(panel: View) = views(panel).filterIsInstance<Button>().single { it.text == "Save remote settings" }
    private fun finishIo() {
        app.io.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun saveUsesEncryptedStorageOffMainAndNeverEchoesOrRetainsTypedKey() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val commands = RemoteCommands(SecureStore(file) {
            assertNotEquals(Looper.getMainLooper().thread, Thread.currentThread())
            key
        })
        val panel = RemoteSettingsPanel(activity, commands) {}
        activity.setContentView(panel)
        try {
            input(panel, "Hologram organization ID").setText("73")
            input(panel, "Hologram API key").setText("do-not-save-in-ui")
            assertTrue(save(panel).performClick())
            assertEquals("", input(panel, "Hologram API key").text.toString())
            finishIo()
            assertTrue(commands.configured())
            assertEquals("73", commands.configuration().orgId)
            assertTrue(views(panel).filterIsInstance<TextView>().any { it.text == "Remote settings saved." })
            assertFalse(views(panel).filterIsInstance<TextView>().any { it.text.contains("do-not-save-in-ui") })
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("do-not-save-in-ui"))
            assertTrue(newCommands().configured())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun hierarchyStateAndReopenedPanelNeverContainTheTypedOrSavedKey() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val commands = newCommands()
        val panel = RemoteSettingsPanel(activity, commands) {}
        activity.setContentView(panel)
        try {
            val secret = input(panel, "Hologram API key")
            secret.setText("do-not-save-in-ui")
            assertFalse(secret.isSaveEnabled)
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, secret.importantForAutofill)
            val state = SparseArray<Parcelable>()
            panel.saveHierarchyState(state)
            assertNull(state[secret.id])
            val reopened = RemoteSettingsPanel(activity, commands) {}
            activity.setContentView(reopened)
            assertEquals("", secret.text.toString())
            reopened.restoreHierarchyState(state)
            assertEquals("", input(reopened, "Hologram API key").text.toString())
            input(reopened, "Hologram organization ID").setText("73")
            input(reopened, "Hologram API key").setText("saved-test-key")
            save(reopened).performClick()
            finishIo()
            val savedPanel = RemoteSettingsPanel(activity, commands) {}
            activity.setContentView(savedPanel)
            assertEquals("73", input(savedPanel, "Hologram organization ID").text.toString())
            assertEquals("", input(savedPanel, "Hologram API key").text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun invalidSettingsStayVisibleAndKeepNonSecretDraftFields() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val commands = newCommands()
        val panel = RemoteSettingsPanel(activity, commands) {}
        activity.setContentView(panel)
        try {
            input(panel, "Hologram HTTPS origin").setText("http://example.org")
            input(panel, "Hologram organization ID").setText("73")
            input(panel, "Hologram API key").setText("do-not-save-in-ui")
            save(panel).performClick()
            finishIo()
            assertFalse(commands.configured())
            assertEquals("http://example.org", input(panel, "Hologram HTTPS origin").text.toString())
            assertEquals("73", input(panel, "Hologram organization ID").text.toString())
            assertEquals("", input(panel, "Hologram API key").text.toString())
            assertTrue(save(panel).isEnabled)
            assertTrue(views(panel).filterIsInstance<TextView>().any { it.text.toString().startsWith("Enter an HTTPS origin") })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun closeButtonAndNativeBackEntryPointClearTheKeyAndNotifyOnce() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var closed = 0
        val panel = RemoteSettingsPanel(activity, newCommands()) { closed++ }
        activity.setContentView(panel)
        try {
            input(panel, "Hologram API key").setText("do-not-save-in-ui")
            views(panel).filterIsInstance<Button>().single { it.text == "Close remote settings" }.performClick()
            panel.close()
            assertEquals(1, closed)
            assertEquals("", input(panel, "Hologram API key").text.toString())
            assertFalse(file.exists())
        } finally { controller.pause().stop().destroy() }
    }
}
