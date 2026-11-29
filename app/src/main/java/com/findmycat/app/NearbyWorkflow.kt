package com.findmycat.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID

object TrackerServices {
    val TRANSFER: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val QORVO: UUID = UUID.fromString("2E938FD0-6A61-11ED-A1EB-0242AC120002")
    val ALL: Set<UUID> = setOf(TRANSFER, QORVO)
}

enum class RadioAvailability { AVAILABLE, PERMISSION_REQUIRED, UNAVAILABLE, DISABLED, LOCATION_DISABLED }
data class RadioAdvertisement(val radioId: String, val name: String, val services: Set<UUID>, val rssi: Int)
data class NearbyDiscovery(val radioId: String, val name: String, val rssi: Int?, val lastSeenMs: Long)
enum class NearbyPhase { PAUSED, SCANNING, CONNECTING, DISCOVERING, SUBSCRIBING, READY, DISCONNECTED, FAILED, CLOSED }
data class NearbyState(val phase: NearbyPhase = NearbyPhase.PAUSED,
    val discoveries: List<NearbyDiscovery> = emptyList(), val radioId: String? = null,
    val rssi: Int? = null, val stale: Boolean = true, val message: String? = null,
    val availability: RadioAvailability = RadioAvailability.AVAILABLE)

fun interface RadioCancellation { fun cancel() }
interface RadioClock {
    fun now(): Long
    fun after(delayMs: Long, action: () -> Unit): RadioCancellation
}
class MainRadioClock : RadioClock {
    private val main = Handler(Looper.getMainLooper())
    override fun now() = SystemClock.elapsedRealtime()
    override fun after(delayMs: Long, action: () -> Unit): RadioCancellation {
        val task = Runnable { action() }
        main.postDelayed(task, delayMs)
        return RadioCancellation { main.removeCallbacks(task) }
    }
}

/** Transport callbacks arrive asynchronously on the workflow's thread (the main thread in production). */
interface TrackerRadio {
    fun availability(): RadioAvailability
    fun startScan(services: Set<UUID>, discovered: (RadioAdvertisement) -> Unit, failed: (String) -> Unit)
    fun stopScan()
    fun connect(radioId: String, listener: Listener): Link
    interface Link {
        fun discoverServices()
        fun subscribe()
        fun readRssi()
        fun close()
    }
    interface Listener {
        fun connected()
        fun servicesDiscovered()
        fun notificationsReady()
        fun rssi(value: Int?)
        fun disconnected()
        fun failed(message: String)
        fun notification(value: ByteArray)
    }
}

/** Public foreground scan/finder boundary. Own it and call it on one thread. */
class NearbyWorkflow(private val radio: TrackerRadio, private val clock: RadioClock,
    private val associations: TrackerAssociations, private val scope: String, private val deviceId: Long?,
    private val onSelected: (String) -> Unit = {}, private val changed: (NearbyState) -> Unit = {}) {
    var state = NearbyState()
        private set
    private var active = false
    private var closed = false
    private var generation = 0L
    private var selectedRadio: String? = null
    private var loaded = false
    private var link: TrackerRadio.Link? = null
    private var tick: RadioCancellation? = null
    private var timeout: RadioCancellation? = null
    private var rssiPending = false
    private var nextRead = 0L
    private var lastReading: Long? = null
    private val discoveries = linkedMapOf<String, NearbyDiscovery>()

    fun resume() {
        if (closed || active) return
        active = true
        try {
            if (!loaded) {
                selectedRadio = deviceId?.let { associations.get(scope, it) }
                loaded = true
            }
            val availability = radio.availability()
            if (availability != RadioAvailability.AVAILABLE) { unavailable(availability); return }
            if (selectedRadio == null) startScan() else connect(selectedRadio!!)
        } catch (_: Exception) { fail("Secure association storage is unavailable. Cloud functions remain available.") }
    }

    /** Choose a different radio explicitly. Keep the saved association until the replacement is selected. */
    fun scan() {
        if (closed) return
        release()
        selectedRadio = null; loaded = true; active = false
        resume()
    }

    fun select(radioId: String): Boolean {
        if (!active || state.phase != NearbyPhase.SCANNING) return false
        val found = discoveries[radioId] ?: return false
        if (clock.now() - found.lastSeenMs >= 5_000) return false
        if (radio.availability() != RadioAvailability.AVAILABLE) { unavailable(radio.availability()); return false }
        try {
            if (associations.isAssociated(scope, radioId, deviceId)) return false
            if (deviceId != null) associations.put(scope, deviceId, radioId)
        } catch (_: Exception) { fail("Cannot save this association securely. Cloud functions remain available."); return false }
        release()
        selectedRadio = if (deviceId == null) null else radioId
        if (deviceId == null) {
            active = false
            publish(NearbyState(NearbyPhase.PAUSED, radioId = radioId))
            onSelected(radioId)
        } else connect(radioId)
        return true
    }

    fun pause() {
        if (closed) return
        active = false; release()
        publish(NearbyState(NearbyPhase.PAUSED, radioId = selectedRadio))
    }

    fun close() {
        if (closed) return
        active = false; closed = true; release()
        publish(NearbyState(NearbyPhase.CLOSED, radioId = selectedRadio))
    }

    private fun startScan() {
        val token = ++generation
        discoveries.clear()
        publish(NearbyState(NearbyPhase.SCANNING))
        // Validate storage before starting a scan. A corrupt record must not expose associated radios as new.
        associations.isAssociated(scope, "")
        radio.startScan(TrackerServices.ALL, { advertisement ->
            if (active && token == generation && state.phase == NearbyPhase.SCANNING &&
                advertisement.radioId.isNotBlank() && advertisement.radioId.length <= 128 &&
                advertisement.services.any { it in TrackerServices.ALL }) {
                try {
                    if (!associations.isAssociated(scope, advertisement.radioId, deviceId)) {
                        discoveries[advertisement.radioId] = NearbyDiscovery(advertisement.radioId,
                            advertisement.name.take(120).ifBlank { "Unnamed tracker" }, validRssi(advertisement.rssi), clock.now())
                        publish(state.copy(discoveries = discoveries.values.toList()))
                    }
                } catch (_: Exception) { fail("Secure association storage is unavailable. Cloud functions remain available.") }
            }
        }, { message -> if (active && token == generation) fail(message) })
        if (active && token == generation) scheduleTick()
    }

    private fun connect(radioId: String) {
        val token = ++generation
        lastReading = null; rssiPending = false
        publish(NearbyState(NearbyPhase.CONNECTING, radioId = radioId))
        armTimeout("Connection timed out. The tracker may not be in range.", 15_000)
        val listener = object : TrackerRadio.Listener {
            private fun current() = active && token == generation
            override fun connected() {
                if (!current() || state.phase != NearbyPhase.CONNECTING) return
                publish(state.copy(phase = NearbyPhase.DISCOVERING))
                armTimeout("Bluetooth service discovery timed out.")
                operation { it.discoverServices() }
            }
            override fun servicesDiscovered() {
                if (!current() || state.phase != NearbyPhase.DISCOVERING) return
                publish(state.copy(phase = NearbyPhase.SUBSCRIBING))
                armTimeout("Bluetooth notification setup timed out.")
                operation { it.subscribe() }
            }
            override fun notificationsReady() {
                if (!current() || state.phase != NearbyPhase.SUBSCRIBING) return
                timeout?.cancel(); timeout = null
                publish(state.copy(phase = NearbyPhase.READY))
                nextRead = clock.now()
                poll()
            }
            override fun rssi(value: Int?) {
                if (!current() || state.phase != NearbyPhase.READY || !rssiPending) return
                rssiPending = false; timeout?.cancel(); timeout = null
                validRssi(value)?.let {
                    lastReading = clock.now()
                    publish(state.copy(rssi = it, stale = false, message = null))
                }
            }
            override fun disconnected() {
                if (!current()) return
                release()
                publish(state.copy(phase = NearbyPhase.DISCONNECTED, discoveries = emptyList(), rssi = null, stale = true,
                    message = "Disconnected. The tracker may not be in range. Retry or choose a nearby tracker."))
            }
            override fun failed(message: String) { if (current()) fail(message) }
            override fun notification(value: ByteArray) {
                // ponytail: no documented Android ranging protocol. Ignore bytes; never derive an RSSI or send a reply.
            }
        }
        try { link = radio.connect(radioId, listener) }
        catch (_: Exception) { fail("Cannot connect to this tracker. Retry or choose a nearby tracker.") }
        if (active && token == generation) scheduleTick()
    }

    private fun operation(action: (TrackerRadio.Link) -> Unit) {
        try { link?.let(action) ?: fail("Bluetooth connection is unavailable. Retry.") }
        catch (_: Exception) { fail("Bluetooth operation failed. Retry or choose a nearby tracker.") }
    }

    private fun poll() {
        if (state.phase != NearbyPhase.READY) return
        if (lastReading?.let { clock.now() - it >= 3_000 } != false && !state.stale)
            publish(state.copy(rssi = null, stale = true))
        if (!rssiPending && clock.now() >= nextRead) {
            rssiPending = true; nextRead = clock.now() + 500
            armTimeout("Bluetooth signal reading timed out. Retry.")
            operation { it.readRssi() }
        }
    }

    private fun scheduleTick() {
        tick?.cancel()
        val token = generation
        tick = clock.after(500) {
            tick = null
            if (active && token == generation) {
                val availability = radio.availability()
                if (availability != RadioAvailability.AVAILABLE) unavailable(availability)
                else {
                    if (state.phase == NearbyPhase.SCANNING) {
                        discoveries.entries.removeAll { clock.now() - it.value.lastSeenMs >= 5_000 }
                        publish(state.copy(discoveries = discoveries.values.toList()))
                    } else poll()
                    if (active && token == generation) scheduleTick()
                }
            }
        }
    }

    private fun armTimeout(message: String, delay: Long = 10_000) {
        timeout?.cancel()
        val token = generation
        timeout = clock.after(delay) { if (active && token == generation) fail(message) }
    }

    private fun unavailable(availability: RadioAvailability) {
        release(); active = false
        val message = when (availability) {
            RadioAvailability.PERMISSION_REQUIRED -> "Bluetooth permission is required for nearby finding. Cloud functions remain available."
            RadioAvailability.UNAVAILABLE -> "Bluetooth LE is unavailable on this device. Cloud functions remain available."
            RadioAvailability.DISABLED -> "Bluetooth is off. Turn it on and retry. Cloud functions remain available."
            RadioAvailability.LOCATION_DISABLED -> "Turn on device Location for Bluetooth scanning, then retry. Cloud functions remain available."
            RadioAvailability.AVAILABLE -> null
        }
        publish(NearbyState(NearbyPhase.FAILED, radioId = selectedRadio, message = message, availability = availability))
    }
    private fun fail(message: String) {
        release(); active = false
        publish(NearbyState(NearbyPhase.FAILED, radioId = selectedRadio, message = message))
    }
    private fun release() {
        generation++
        tick?.cancel(); tick = null; timeout?.cancel(); timeout = null
        try { radio.stopScan() } catch (_: Exception) { /* Permission may have been revoked. */ }
        val old = link; link = null
        try { old?.close() } catch (_: Exception) { /* Release remains idempotent after adapter loss. */ }
        discoveries.clear(); rssiPending = false; lastReading = null
    }
    private fun publish(next: NearbyState) { state = next; changed(next) }
    private fun validRssi(value: Int?): Int? = value?.takeIf { it in -127..20 }
}
