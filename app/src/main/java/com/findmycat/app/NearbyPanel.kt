package com.findmycat.app

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Native scan-to-add / explicit association / RSSI surface. Forward Activity lifecycle and permission results. */
class NearbyPanel(activity: Activity, app: FindMyCatApp, scope: String, private val device: Device?,
    onSelected: (radioId: String) -> Unit, private val onClose: () -> Unit,
    associations: TrackerAssociations = TrackerAssociations.create(app),
    radio: TrackerRadio = AndroidTrackerRadio(activity), clock: RadioClock = MainRadioClock()) : LinearLayout(activity) {
    private val owner = activity
    private var resumed = false
    private var closed = false
    private val title = label(device?.let { "Find ${it.name}" } ?: "Nearby trackers")
    private val status = label("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val signal = label("")
    private val retry = Button(activity).apply {
        text = "Retry"
        setOnClickListener {
            if (workflow.state.availability == RadioAvailability.PERMISSION_REQUIRED) requestPermission()
            else { workflow.pause(); if (resumed) workflow.resume() }
        }
    }
    private val settings = Button(activity).apply {
        text = "Open app permission settings"
        setOnClickListener {
            try { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:${activity.packageName}"))) }
            catch (_: RuntimeException) { status.text = "Open this app in Android Settings and grant Nearby devices and Location access." }
        }
    }
    private val replace = Button(activity).apply {
        text = "Choose or replace nearby tracker"
        setOnClickListener { if (resumed) workflow.scan() }
    }
    private val rows = LinearLayout(activity).apply { orientation = VERTICAL }
    private val rowButtons = linkedMapOf<String, Button>()
    private lateinit var workflow: NearbyWorkflow

    init {
        workflow = NearbyWorkflow(radio, clock, associations, scope, device?.id, onSelected, ::render)
        orientation = VERTICAL
        val padding = dp(12)
        setPadding(padding, padding, padding, padding)
        title.textSize = 22f
        if (android.os.Build.VERSION.SDK_INT >= 28) title.isAccessibilityHeading = true
        val content = LinearLayout(activity).apply { orientation = VERTICAL }
        content.addView(title)
        content.addView(label("Precise ranging unavailable"))
        content.addView(label("Use actual Bluetooth signal strength. Distance and direction are unavailable."))
        if (device != null) content.addView(label("Choose a nearby radio to associate with this account device. This keeps its backend unique ID unchanged. If its radio address changes, choose it again."))
        content.addView(status); content.addView(signal)
        content.addView(retry); content.addView(settings); content.addView(replace); content.addView(rows)
        addView(ScrollView(activity).apply { addView(content) }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(Button(activity).apply {
            text = if (device == null) "Close nearby trackers" else "Cancel Find"
            setOnClickListener { close(); onClose() }
        })
        render(workflow.state)
    }

    fun resume() {
        if (closed) return
        resumed = true; workflow.resume()
    }
    fun pause() { resumed = false; workflow.pause() }
    fun close() {
        if (closed) return
        closed = true; resumed = false; workflow.close()
    }
    /** Call from onRequestPermissionsResult for PERMISSION_REQUEST. It does not automatically prompt again. */
    fun permissionResult() {
        if (!closed && resumed) { workflow.pause(); workflow.resume() }
    }

    private fun requestPermission() {
        val requested = AndroidTrackerRadio.requiredPermissions()
        if (requested.all { owner.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) permissionResult()
        // Android 12+ requires coarse and fine in the same request, including an approximate-to-precise upgrade.
        else owner.requestPermissions(requested, PERMISSION_REQUEST)
    }

    private fun render(state: NearbyState) {
        status.text = state.message ?: when (state.phase) {
            NearbyPhase.SCANNING -> if (state.discoveries.isEmpty()) "Scanning. No unassociated trackers in range yet."
                else if (device == null) "Choose a tracker to open the add form. Enter its backend unique ID separately."
                else "Choose a tracker to associate with this account device."
            NearbyPhase.CONNECTING -> "Connecting. The tracker may not be in range."
            NearbyPhase.DISCOVERING -> "Connected. Discovering Bluetooth services…"
            NearbyPhase.SUBSCRIBING -> "Connected. Waiting for notification readiness…"
            NearbyPhase.READY -> "Connected. Bluetooth is ready."
            NearbyPhase.DISCONNECTED -> "Disconnected. Tracker not in range."
            NearbyPhase.FAILED -> "Nearby finding is unavailable. Cloud functions remain available."
            NearbyPhase.PAUSED -> "Nearby finding paused."
            NearbyPhase.CLOSED -> "Nearby finding closed."
        }
        signal.text = if (state.phase == NearbyPhase.READY && !state.stale && state.rssi != null)
            "Signal strength: ${state.rssi} dBm"
        else if (state.phase == NearbyPhase.READY) "Signal strength unavailable or stale. No current reading."
        else "No current connected signal reading."
        retry.text = if (state.availability == RadioAvailability.PERMISSION_REQUIRED) "Grant Bluetooth and Location permission" else "Retry"
        retry.visibility = if (state.phase in listOf(NearbyPhase.FAILED, NearbyPhase.DISCONNECTED)) VISIBLE else GONE
        settings.visibility = if (state.availability == RadioAvailability.PERMISSION_REQUIRED) VISIBLE else GONE
        replace.visibility = if (device != null && state.phase != NearbyPhase.SCANNING && state.phase != NearbyPhase.CLOSED) VISIBLE else GONE
        val ids = state.discoveries.map { it.radioId }.toSet()
        rowButtons.keys.filter { it !in ids }.forEach { id -> rows.removeView(rowButtons.remove(id)) }
        state.discoveries.forEach { discovery ->
            val button = rowButtons.getOrPut(discovery.radioId) {
                Button(owner).apply {
                    minHeight = dp(48)
                    setOnClickListener { workflow.select(discovery.radioId) }
                    rows.addView(this)
                }
            }
            button.text = "${discovery.name}\nRadio ${discovery.radioId}\n${discovery.rssi?.let { "$it dBm" } ?: "Signal unavailable"}"
        }
    }
    private fun label(value: String) = TextView(context).apply {
        text = value; textSize = 16f; setPadding(0, dp(4), 0, dp(4))
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object { const val PERMISSION_REQUEST = 5107 }
}
