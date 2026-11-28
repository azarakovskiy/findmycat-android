package com.findmycat.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.time.Instant
import java.util.concurrent.Executors

/** Foreground Home surface. Only the map tile provider and platform geocoder are replaceable boundaries. */
class HomeView(private val activity: MainActivity, private val app: FindMyCatApp, saved: Bundle?,
               refresh: () -> Unit, configure: () -> Unit) : LinearLayout(activity) {
    private val map = MapView(activity, app.createTileProvider()).apply {
        id = R.id.tracker_map
        setMultiTouchControls(true)
        controller.setZoom(saved?.getDouble("zoom", 2.0) ?: 2.0)
        controller.setCenter(GeoPoint(saved?.getDouble("latitude", 0.0) ?: 0.0, saved?.getDouble("longitude", 0.0) ?: 0.0))
        contentDescription = "Tracker map. Drag to move. Pinch or use zoom controls to zoom."
    }
    private val connection = label("")
    private val locationStatus = label("")
    private val toggle = Button(activity).apply { id = R.id.drawer_toggle }
    private val rows = LinearLayout(activity).apply { id = R.id.device_rows; orientation = VERTICAL }
    private val drawer = ScrollView(activity).apply { addView(rows) }
    private var expanded = saved?.getBoolean("drawer", true) ?: true
    private var selected = saved?.getLong("selected", -1L) ?: -1L
    private var fitted = saved?.getBoolean("fitted", false) ?: false
    private var home: SessionState.Home? = null
    private var closed = false
    private var resumed = false
    private val main = Handler(Looper.getMainLooper())
    private val geocoder = Executors.newSingleThreadExecutor()
    private val addresses = object : LinkedHashMap<Pair<Double, Double>, String>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Double, Double>, String>?) = size > 128
    }
    private val pending = mutableSetOf<Pair<Double, Double>>()
    private var userLocation: MyLocationNewOverlay? = null
    private val tick = object : Runnable {
        override fun run() { if (!closed && resumed) { renderRows(); main.postDelayed(this, 60_000) } }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(dp(8) + insets.systemWindowInsetLeft, dp(8) + insets.systemWindowInsetTop,
                dp(8) + insets.systemWindowInsetRight, dp(8) + insets.systemWindowInsetBottom)
            insets
        }
        addView(label("Home").apply { textSize = 24f })
        addView(connection.apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        addView(LinearLayout(activity).apply {
            addView(control(R.id.refresh, "Refresh", refresh), LayoutParams(0, dp(48), 1f))
            addView(control(R.id.change_endpoint, "Change endpoint", configure), LayoutParams(0, dp(48), 1f))
            addView(control(R.id.user_location, "My location") { requestLocation() }, LayoutParams(0, dp(48), 1f))
        })
        addView(locationStatus)
        addView(map, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(label("© OpenStreetMap contributors — https://www.openstreetmap.org/copyright").apply {
            textSize = 12f
            Linkify.addLinks(this, Linkify.WEB_URLS)
            movementMethod = LinkMovementMethod.getInstance()
        })
        addView(toggle.apply { setOnClickListener { expanded = !expanded; sizeDrawer() } }, LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))
        addView(drawer, LayoutParams(LayoutParams.MATCH_PARENT, dp(160)))
        sizeDrawer()
        map.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitInitial() }
    }

    fun update(state: SessionState.Home) {
        home = state
        connection.text = when (state.connection) {
            CloudConnection.LIVE -> "Live updates"
            CloudConnection.CONNECTING -> "Connecting. Known data may be stale."
            CloudConnection.STALE -> "Stale data"
            CloudConnection.ERROR -> "Live updates unavailable"
        } + (state.message?.let { "\n$it" } ?: "")
        if (state.devices.none { it.id == selected }) selected = -1
        map.overlays.removeAll { it is Marker }
        val positions = state.positions.associateBy { it.deviceId }
        state.devices.forEach { device ->
            val point = positions[device.id]?.point() ?: return@forEach
            val marker = Marker(map).apply {
                position = point
                title = "${safeEmoji(device.emoji)} ${device.name}"
                icon = emojiIcon(safeEmoji(device.emoji))
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                setOnMarkerClickListener { _, _ -> selected = device.id; expanded = true; sizeDrawer(); renderRows(); true }
            }
            map.overlays.add(marker)
        }
        fitInitial()
        renderRows()
        map.invalidate()
    }

    private fun fitInitial() {
        if (fitted || map.width == 0 || map.height == 0) return
        val state = home ?: return
        val ids = state.devices.map { it.id }.toSet()
        val points = state.positions.filter { it.deviceId in ids }.mapNotNull { it.point() }
        if (points.isEmpty()) return
        fitted = true
        if (points.size == 1) { map.controller.setZoom(15.0); map.controller.setCenter(points.single()) }
        else map.zoomToBoundingBox(BoundingBox.fromGeoPoints(points), false, dp(40), 17.0, null)
    }

    private fun renderRows() {
        val state = home ?: return
        val positions = state.positions.associateBy { it.deviceId }
        rows.removeAllViews()
        if (state.devices.isEmpty()) rows.addView(label("No trackers in this account."))
        state.devices.forEach { device ->
            val position = positions[device.id]
            val point = position?.point()
            val location = if (point == null) "Location unavailable" else address(point)
            val status = when (device.status) { "online" -> "Online"; "offline" -> "Offline"; else -> "Connection status unknown" }
            val row = label("${safeEmoji(device.emoji)} ${device.name} — ID ${device.uniqueId}\n$status · $location\n${battery(position?.batteryLevel)} · ${lastSeen(device.lastUpdate ?: position?.fixTime, app.now())}" +
                if (selected == device.id) "\nSelected: ${device.name}\n${point?.let { "Known coordinates: ${it.latitude}, ${it.longitude}" } ?: "No valid known coordinates"}" else "").apply {
                tag = device.id
                isSelected = selected == device.id
                isClickable = true
                isFocusable = true
                minHeight = dp(64)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setBackgroundColor(if (isSelected) 0xffd9edff.toInt() else 0xfff5f5f5.toInt())
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, batteryIcon(position?.batteryLevel), null)
                setOnClickListener { selected = if (selected == device.id) -1 else device.id; renderRows() }
            }
            rows.addView(row)
        }
    }

    private fun address(point: GeoPoint): String {
        val key = point.latitude to point.longitude
        addresses[key]?.let { return it }
        if (pending.add(key)) geocoder.execute {
            val value = try { app.geocode(point.latitude, point.longitude) } catch (_: Exception) { null }
            main.post {
                if (!closed) {
                    pending.remove(key)
                    addresses[key] = value ?: "Address unavailable (${String.format(java.util.Locale.ROOT, "%.4f, %.4f", key.first, key.second)})"
                    renderRows()
                }
            }
        }
        return "Address loading… (${String.format(java.util.Locale.ROOT, "%.4f, %.4f", key.first, key.second)})"
    }

    private fun sizeDrawer() {
        toggle.text = if (expanded) "Collapse trackers" else "Expand trackers"
        drawer.layoutParams?.height = if (expanded) dp(180).coerceAtMost(resources.displayMetrics.heightPixels / 3) else dp(64)
        drawer.requestLayout()
    }

    fun save(): Bundle = Bundle().apply {
        putDouble("latitude", map.mapCenter.latitude); putDouble("longitude", map.mapCenter.longitude)
        putDouble("zoom", map.zoomLevelDouble); putLong("selected", selected)
        putBoolean("drawer", expanded); putBoolean("fitted", fitted)
    }

    fun resume() {
        resumed = true
        map.onResume()
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) enableLocation()
        main.removeCallbacks(tick); main.postDelayed(tick, 60_000)
    }
    fun pause() {
        resumed = false
        main.removeCallbacks(tick)
        userLocation?.disableMyLocation()
        map.onPause()
    }
    fun close() {
        closed = true
        pause()
        geocoder.shutdownNow()
        main.removeCallbacksAndMessages(null)
        map.onDetach()
    }
    private fun requestLocation() {
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) enableLocation()
        else activity.requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 20)
    }
    fun locationResult(granted: Boolean) {
        if (granted && resumed) enableLocation()
        else locationStatus.text = "Location permission denied. Cloud trackers remain available."
    }
    private fun enableLocation() {
        if (!resumed || closed) return
        try {
            val overlay = userLocation ?: MyLocationNewOverlay(GpsMyLocationProvider(activity).apply {
                locationSources.clear()
                addLocationSource(android.location.LocationManager.NETWORK_PROVIDER)
            }, map).also { userLocation = it; map.overlays.add(it) }
            locationStatus.text = if (overlay.enableMyLocation()) "User location enabled when available." else "User location unavailable. Cloud trackers remain available."
        } catch (_: SecurityException) { locationResult(false) }
    }
    private fun label(value: String) = TextView(activity).apply { text = value; textSize = 14f }
    private fun control(viewId: Int, value: String, action: () -> Unit) = Button(activity).apply {
        id = viewId; text = value; setOnClickListener { action() }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun emojiIcon(emoji: String): BitmapDrawable {
        val size = dp(44)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dp(32).toFloat(); textAlign = Paint.Align.CENTER }
        Canvas(bitmap).drawText(emoji, size / 2f, size * .78f, paint)
        return BitmapDrawable(resources, bitmap)
    }
    private fun batteryIcon(value: Double?): BitmapDrawable? {
        val level = batteryLevel(value) ?: return null
        val bitmap = Bitmap.createBitmap(dp(32), dp(20), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff202020.toInt(); style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
        canvas.drawRect(dp(1).toFloat(), dp(2).toFloat(), dp(27).toFloat(), dp(18).toFloat(), paint)
        paint.style = Paint.Style.FILL
        canvas.drawRect(dp(28).toFloat(), dp(7).toFloat(), dp(31).toFloat(), dp(13).toFloat(), paint)
        if (level > 0) canvas.drawRect(dp(4).toFloat(), dp(5).toFloat(), dp(4 + level * 5).toFloat(), dp(15).toFloat(), paint)
        return BitmapDrawable(resources, bitmap)
    }
}

private fun Position.point(): GeoPoint? {
    val lat = latitude ?: return null
    val lon = longitude ?: return null
    return if (valid && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) GeoPoint(lat, lon) else null
}

private fun safeEmoji(value: String?): String {
    if (value == null || value.length > 32) return "🐈"
    val iterator = android.icu.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
    iterator.setText(value)
    if (iterator.first() != 0 || iterator.next() != value.length) return "🐈"
    val points = value.codePoints().toArray()
    if (points.any { it in '0'.code..'9'.code || it == '#'.code || it == '*'.code } && 0x20e3 !in points) return "🐈"
    val hasEmoji = points.any { android.icu.lang.UCharacter.hasBinaryProperty(it, android.icu.lang.UProperty.EMOJI) }
    val safe = points.all { android.icu.lang.UCharacter.hasBinaryProperty(it, android.icu.lang.UProperty.EMOJI) || it in setOf(0x200d, 0xfe0f, 0x20e3) }
    return if (hasEmoji && safe) value else "🐈"
}

private fun battery(value: Double?): String {
    val level = batteryLevel(value) ?: return "Battery unavailable"
    return "Battery ${value!!.toInt()}% [${"▰".repeat(level)}${"▱".repeat(4 - level)}]"
}

private fun batteryLevel(value: Double?): Int? {
    if (value == null || !value.isFinite() || value !in 0.0..100.0) return null
    return when (value.toInt()) { in 0..12 -> 0; in 13..37 -> 1; in 38..62 -> 2; in 63..87 -> 3; else -> 4 }
}

private fun lastSeen(value: String?, now: Instant): String {
    val instant = try { Instant.parse(value) } catch (_: Exception) { return "Last seen unavailable" }
    val seconds = java.time.Duration.between(instant, now).seconds
    if (seconds < -60) return "Last seen unavailable (future time)"
    val relative = when { seconds < 60 -> "just now"; seconds < 3600 -> "${seconds / 60} min ago"; seconds < 86400 -> "${seconds / 3600} h ago"; else -> "${seconds / 86400} days ago" }
    return "Last seen $relative" + if (seconds >= 300) " (stale)" else ""
}
