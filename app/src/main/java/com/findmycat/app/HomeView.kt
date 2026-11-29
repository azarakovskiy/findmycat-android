package com.findmycat.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.LinkMovementMethod

import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.Dimension
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.MapPosition
import org.mapsforge.core.util.LatLongUtils
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.android.view.MapView
import java.time.Instant
import java.util.concurrent.Executors

/** Foreground Home surface. Map tile URLs and the platform geocoder are external boundaries. */
class HomeView(private val activity: MainActivity, private val app: FindMyCatApp, saved: Bundle?,
               refresh: () -> Unit, configure: () -> Unit,
               private val onAction: (String, Device?) -> Unit = { _, _ -> }) : LinearLayout(activity) {
    private val map = MapView(activity).apply {
        id = R.id.tracker_map
        model.displayModel.setFixedTileSize(256)
        setZoomLevelMin(0); setZoomLevelMax(19)
        model.mapViewPosition.setMapPosition(MapPosition(
            LatLong(saved?.getDouble("latitude", 0.0) ?: 0.0, saved?.getDouble("longitude", 0.0) ?: 0.0),
            (saved?.getDouble("zoom", 2.0) ?: 2.0).toInt().coerceIn(0, 19).toByte()), false)
        setBuiltInZoomControls(true)
        contentDescription = "Tracker map. Drag to move. Pinch or use zoom controls to zoom."
    }
    private val tiles = RasterTileLayer(map.model.mapViewPosition, app.createTileSource(), app.tileClient, app::now)
    private val connection = label("")
    private val locationStatus = label("")
    private val actionStatus = label("")
    private val toggle = Button(activity).apply { id = R.id.drawer_toggle }
    private val rows = LinearLayout(activity).apply { id = R.id.device_rows; orientation = VERTICAL }
    private val details = LinearLayout(activity).apply { orientation = VERTICAL }
    private val drawer = ScrollView(activity).apply { addView(details) }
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
    private val locations = activity.getSystemService(LocationManager::class.java)
    private var userLocation: TextView? = null
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!resumed || closed) return
            if (!location.latitude.isFinite() || !location.longitude.isFinite() || location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
            val view = userLocation ?: label("●").apply {
                textSize = 24f; setTextColor(0xff1565c0.toInt()); contentDescription = "Your approximate location"
            }.also { userLocation = it; map.addView(it) }
            view.layoutParams = MapView.LayoutParams(dp(32), dp(40),
                LatLong(location.latitude.coerceIn(MercatorProjection.LATITUDE_MIN, MercatorProjection.LATITUDE_MAX), location.longitude),
                MapView.LayoutParams.Alignment.CENTER)
            map.requestLayout()
        }
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) {
            if (resumed && !closed) locationStatus.text = "User location unavailable. Cloud trackers remain available."
        }
        @Deprecated("Required on API 26")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }
    private val tick = object : Runnable {
        override fun run() { if (!closed && resumed) { renderRows(); map.layerManager.redrawLayers(); main.postDelayed(this, 60_000) } }
    }

    init {
        orientation = VERTICAL
        map.layerManager.layers.add(tiles)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(dp(8) + insets.systemWindowInsetLeft, dp(8) + insets.systemWindowInsetTop,
                dp(8) + insets.systemWindowInsetRight, dp(8) + insets.systemWindowInsetBottom)
            insets
        }
        // Both regions share actual inset content space. Long text scrolls without shrinking the map.
        addView(map, LayoutParams(LayoutParams.MATCH_PARENT, 0, 3f))
        addView(LinearLayout(activity).apply {
            isBaselineAligned = false
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(label("© OpenStreetMap contributors").apply {
                textSize = 12f
                text = android.text.SpannableString(text).apply {
                    setSpan(android.text.style.URLSpan("https://www.openstreetmap.org/copyright"), 0, length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                movementMethod = LinkMovementMethod.getInstance()
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(control(R.id.map_notices, "Notices") { showNotices() }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        })
        addView(drawer, LayoutParams(LayoutParams.MATCH_PARENT, 0, 2f))
        details.addView(label("Home").apply { textSize = 24f })
        details.addView(connection.apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        details.addView(control(R.id.refresh, "Refresh", refresh))
        details.addView(control(R.id.change_endpoint, "Change endpoint", configure))
        details.addView(control(R.id.user_location, "My location") { requestLocation() })
        details.addView(locationStatus)
        details.addView(control(R.id.add_tracker, "Add tracker") { onAction("add", null) })
        details.addView(control(R.id.reset_associations, "Reset Bluetooth associations") { onAction("reset_associations", null) })
        details.addView(control(R.id.remote_settings, "Remote command settings") { onAction("remote_settings", null) })
        details.addView(actionStatus.apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        details.addView(toggle.apply { minHeight = dp(48); setOnClickListener { expanded = !expanded; sizeDrawer() } })
        details.addView(rows)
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
        for (i in map.childCount - 1 downTo 0) if (map.getChildAt(i).tag is Long) map.removeViewAt(i)
        val positions = state.positions.associateBy { it.deviceId }
        state.devices.forEach { device ->
            val point = positions[device.id]?.point() ?: return@forEach
            val marker = label(safeEmoji(device.emoji)).apply {
                tag = device.id
                textSize = 32f
                gravity = android.view.Gravity.CENTER
                contentDescription = "${safeEmoji(device.emoji)} ${device.name}"
                isFocusable = true
                setOnClickListener { selected = device.id; expanded = true; sizeDrawer(); renderRows() }
            }
            map.addView(marker, MapView.LayoutParams(dp(48), dp(48), point, MapView.LayoutParams.Alignment.BOTTOM_CENTER))
        }
        fitInitial()
        renderRows()
        map.invalidate()
    }

    private fun fitInitial() {
        if (fitted || map.width <= dp(80) || map.height <= dp(80)) return
        val state = home ?: return
        val ids = state.devices.map { it.id }.toSet()
        val points = state.positions.filter { it.deviceId in ids }.mapNotNull { it.point() }
        if (points.isEmpty()) return
        fitted = true
        val bounds = BoundingBox(points)
        val zoom = LatLongUtils.zoomForBounds(Dimension(map.width - dp(80), map.height - dp(80)), bounds, 256).toInt().coerceIn(0, 15).toByte()
        val middleY = (MercatorProjection.latitudeToPixelY(bounds.minLatitude, 256L) + MercatorProjection.latitudeToPixelY(bounds.maxLatitude, 256L)) / 2
        val center = LatLong(MercatorProjection.pixelYToLatitude(middleY, 256L), (bounds.minLongitude + bounds.maxLongitude) / 2)
        map.model.mapViewPosition.setMapPosition(MapPosition(center, zoom), false)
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
            if (selected == device.id) {
                rows.addView(LinearLayout(activity).apply {
                    orientation = HORIZONTAL
                    addView(control(R.id.find_tracker, "Find") { onAction("find", device) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(control(R.id.edit_tracker, "Edit") { onAction("edit", device) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(control(R.id.remove_tracker, "Remove") { onAction("remove", device) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                })
                rows.addView(LinearLayout(activity).apply {
                    orientation = HORIZONTAL
                    addView(control(R.id.ping_tracker, "Ping") { onAction("ping", device) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(control(R.id.lost_tracker, "Lost") { onAction("lost", device) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                })
            }
        }
    }

    fun actionMessage(value: String) { actionStatus.text = value }

    private fun address(point: LatLong): String {
        val key = point.latitude to point.longitude
        addresses[key]?.let { return it }
        if (resumed && !closed && pending.add(key)) geocoder.execute {
            val value = try { app.geocode(point.latitude, point.longitude) } catch (_: Exception) { null }
            main.post {
                if (!closed) {
                    pending.remove(key)
                    addresses[key] = value ?: "Address unavailable (${String.format(java.util.Locale.ROOT, "%.4f, %.4f", key.first, key.second)})"
                    if (resumed) renderRows()
                }
            }
        }
        return "Address loading… (${String.format(java.util.Locale.ROOT, "%.4f, %.4f", key.first, key.second)})"
    }

    private fun sizeDrawer() {
        toggle.text = if (expanded) "Collapse trackers" else "Expand trackers"
        rows.visibility = if (expanded) View.VISIBLE else View.GONE
        (drawer.layoutParams as LayoutParams).weight = if (expanded) 2f else 1f
        drawer.requestLayout()
    }

    fun save(): Bundle = Bundle().apply {
        putDouble("latitude", map.model.mapViewPosition.center.latitude); putDouble("longitude", map.model.mapViewPosition.center.longitude)
        putDouble("zoom", map.model.mapViewPosition.zoomLevel.toDouble()); putLong("selected", selected)
        putBoolean("drawer", expanded); putBoolean("fitted", fitted)
    }

    fun resume() {
        resumed = true
        map.layerManager.proceed()
        tiles.onResume()
        renderRows()
        if (activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) enableLocation()
        main.removeCallbacks(tick); main.postDelayed(tick, 60_000)
    }
    fun pause() {
        resumed = false
        main.removeCallbacks(tick)
        locations.removeUpdates(locationListener)
        userLocation?.let { map.removeView(it) }; userLocation = null
        tiles.onPause()
        map.layerManager.pause()
    }
    fun close() {
        if (closed) return
        closed = true
        pause()
        geocoder.shutdownNow()
        main.removeCallbacksAndMessages(null)
        // Mapsforge destroy() signals finish but frees frame bitmaps before the drawing thread exits.
        // Stop that thread first. Poll on the main queue so shutdown never blocks the UI thread.
        map.layerManager.layers.remove(tiles)
        tiles.onDestroy()
        map.layerManager.finish()
        destroyStoppedMap()
    }
    private fun destroyStoppedMap() {
        if (map.layerManager.isAlive) {
            // FrameBufferHA3 can consume an interrupt while waiting for the next displayed frame.
            map.layerManager.finish()
            main.postDelayed({ destroyStoppedMap() }, 16)
        } else {
            tiles.tileCache.destroy()
            map.destroyAll()
        }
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
            locations.removeUpdates(locationListener)
            if (locations.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10_000, 10f, locationListener, Looper.getMainLooper())
                locationStatus.text = "User location enabled when available."
            } else locationStatus.text = "User location unavailable. Cloud trackers remain available."
        } catch (_: SecurityException) { locationResult(false) }
    }
    private fun label(value: String) = TextView(activity).apply { text = value; textSize = 14f }
    private fun showNotices() {
        val titles = arrayOf("Software, map data and source/relink information", "GNU LGPL version 3", "GNU GPL version 3", "Apache License 2.0")
        val paths = arrayOf("THIRD_PARTY_NOTICES.txt", "licenses/LGPL-3.0.txt", "licenses/GPL-3.0.txt", "licenses/Apache-2.0.txt")
        android.app.AlertDialog.Builder(activity).setTitle("Map and software notices").setItems(titles) { _, which ->
            val body = label(activity.assets.open(paths[which]).bufferedReader().use { it.readText() }).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8)); setTextIsSelectable(true)
            }
            android.app.AlertDialog.Builder(activity).setTitle(titles[which])
                .setView(ScrollView(activity).apply { addView(body) }).setPositiveButton("Close", null).show()
        }.setNegativeButton("Close", null).show()
    }
    private fun control(viewId: Int, value: String, action: () -> Unit) = Button(activity).apply {
        id = viewId; text = value; minHeight = dp(48); setOnClickListener { action() }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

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

private fun Position.point(): LatLong? {
    val lat = latitude ?: return null
    val lon = longitude ?: return null
    return if (valid && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0)
        LatLong(lat, lon) else null
}

private fun safeEmoji(value: String?): String {
    if (value == null || value.length > 32) return "🐈"
    val iterator = android.icu.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
    iterator.setText(value)
    if (iterator.first() != 0 || iterator.next() != value.length) return "🐈"
    val points = value.codePoints().toArray()
    if (points.any { it in '0'.code..'9'.code || it == '#'.code || it == '*'.code } && 0x20e3 !in points) return "🐈"
    // API 26's ICU supports the property, but its named Java constant was added in API 28.
    val emojiProperty = android.icu.lang.UCharacter.getPropertyEnum("Emoji")
    val hasEmoji = points.any { android.icu.lang.UCharacter.hasBinaryProperty(it, emojiProperty) }
    val safe = points.all { android.icu.lang.UCharacter.hasBinaryProperty(it, emojiProperty) || it in setOf(0x200d, 0xfe0f, 0x20e3) }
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
