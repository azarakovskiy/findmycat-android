package com.findmycat.app

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.RejectedExecutionException

/** Native standalone settings view. The parent mounts it and owns Back navigation via close(). */
class RemoteSettingsPanel(
    private val activity: Activity,
    private val commands: RemoteCommands,
    private val onClose: () -> Unit
) : ScrollView(activity) {
    private val main = Handler(Looper.getMainLooper())
    private val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val host = input("Hologram HTTPS origin", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    private val organization = input("Hologram organization ID", InputType.TYPE_CLASS_NUMBER)
    private val key = input("Hologram API key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
        isSaveEnabled = false
        setSaveFromParentEnabled(false)
        setFreezesText(false)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
    private val keyHelp = TextView(activity)
    private val status = TextView(activity).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val save = Button(activity).apply { text = "Save remote settings" }
    private var generation = 0
    private var closed = false

    init {
        isFillViewport = true
        setPadding(24, 16, 24, 16)
        addView(form)
        val current = commands.configuration()
        form.addView(TextView(activity).apply { text = "Remote command settings"; textSize = 22f })
        form.addView(TextView(activity).apply {
            text = "Use your Hologram organization and API key. Settings belong to this cloud backend and account. " +
                "Ping and Lost report request acceptance, not tracker receipt."
        })
        field("Hologram HTTPS origin", host)
        host.setText(current.host)
        field("Hologram organization ID", organization)
        organization.setText(current.orgId)
        field("Hologram API key", key)
        keyHelp.text = keyHelpText()
        form.addView(keyHelp)
        status.text = current.message ?: "Remote commands are configured."
        form.addView(status)
        form.addView(save)
        form.addView(Button(activity).apply { text = "Close remote settings"; setOnClickListener { close() } })
        save.setOnClickListener { save() }
    }

    /** Call for native Back before replacing this view. Never returns or preserves the typed key. */
    fun close() {
        if (closed) return
        closed = true
        generation++
        key.text.clear()
        onClose()
    }

    override fun onDetachedFromWindow() {
        generation++
        key.text.clear()
        super.onDetachedFromWindow()
    }

    private fun save() {
        val config = RemoteCommands.Config(host.text.toString(), organization.text.toString(), key.text.toString())
        key.text.clear()
        val token = ++generation
        listOf(host, organization, key, save).forEach { it.isEnabled = false }
        status.text = "Saving remote settings…"
        try {
            (activity.application as FindMyCatApp).io.execute {
                val message = try { commands.configure(config) }
                catch (error: IllegalArgumentException) { error.message ?: "Check the remote settings." }
                catch (_: Exception) { "Secure remote settings could not be saved. Try again." }
                main.post {
                    if (token == generation && !closed && !activity.isDestroyed) {
                        status.text = message
                        keyHelp.text = keyHelpText()
                        listOf(host, organization, key, save).forEach { it.isEnabled = true }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            status.text = "The app is closing. Reopen remote settings to try again."
            listOf(host, organization, key, save).forEach { it.isEnabled = true }
        }
    }

    private fun keyHelpText() = if (commands.configured())
        "A key is saved. Leave blank to keep it for this origin and organization." else "No API key is saved."

    private fun input(label: String, type: Int) = EditText(activity).apply {
        contentDescription = label
        hint = label
        inputType = type
        setSingleLine(true)
        minimumHeight = (48 * resources.displayMetrics.density).toInt()
    }
    private fun field(label: String, input: EditText) {
        input.id = View.generateViewId()
        form.addView(TextView(activity).apply { text = label; labelFor = input.id })
        form.addView(input)
    }
}
