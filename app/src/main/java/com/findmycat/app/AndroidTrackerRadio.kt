package com.findmycat.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

/** Native foreground adapter. No firmware writes, ranging initialization or sound commands exist here. */
@SuppressLint("MissingPermission") // Every public entry checks availability; OS revocation is also caught.
class AndroidTrackerRadio(private val context: Context) : TrackerRadio {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var scanGeneration = 0L

    override fun availability(): RadioAvailability {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return RadioAvailability.UNAVAILABLE
        if (requiredPermissions().any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED })
            return RadioAvailability.PERMISSION_REQUIRED
        return try {
            val adapter = manager?.adapter ?: return RadioAvailability.UNAVAILABLE
            if (!adapter.isEnabled) RadioAvailability.DISABLED
            else if (Build.VERSION.SDK_INT < 31 && !locationEnabled()) RadioAvailability.LOCATION_DISABLED
            else RadioAvailability.AVAILABLE
        } catch (_: SecurityException) { RadioAvailability.PERMISSION_REQUIRED }
        catch (_: RuntimeException) { RadioAvailability.UNAVAILABLE }
    }

    private fun locationEnabled(): Boolean {
        val location = context.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled
        else location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    override fun startScan(services: Set<UUID>, discovered: (RadioAdvertisement) -> Unit, failed: (String) -> Unit) {
        stopScan()
        val token = ++scanGeneration
        fun fail(message: String) { main.post { if (token == scanGeneration) failed(message) } }
        if (availability() != RadioAvailability.AVAILABLE) { fail("Bluetooth is unavailable or lacks permission. Retry after enabling it."); return }
        val callback = object : ScanCallback() {
            private fun deliver(result: ScanResult) {
                main.post {
                    if (token != scanGeneration) return@post
                    try {
                        val record = result.scanRecord ?: return@post
                        val advertised = record.serviceUuids?.map { it.uuid }?.toSet().orEmpty()
                        if (advertised.none { it in services }) return@post
                        discovered(RadioAdvertisement(result.device.address,
                            record.deviceName ?: "Unnamed tracker", advertised, result.rssi))
                    } catch (_: SecurityException) { fail("Bluetooth permission was revoked. Grant permission and retry.") }
                    catch (_: RuntimeException) { fail("Bluetooth returned an invalid scan result. Retry.") }
                }
            }
            override fun onScanResult(callbackType: Int, result: ScanResult) = deliver(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach(::deliver) }
            override fun onScanFailed(errorCode: Int) { fail("Bluetooth scan failed ($errorCode). Wait a moment and retry.") }
        }
        try {
            val nativeScanner = manager?.adapter?.bluetoothLeScanner ?: run { fail("Bluetooth scanner is unavailable. Retry."); return }
            scanner = nativeScanner; scanCallback = callback
            nativeScanner.startScan(services.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() },
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0).build(), callback)
        } catch (_: SecurityException) { fail("Bluetooth permission was revoked. Grant permission and retry.") }
        catch (_: RuntimeException) { fail("Bluetooth scanning could not start. Retry.") }
    }

    override fun stopScan() {
        scanGeneration++
        val oldScanner = scanner; val oldCallback = scanCallback
        scanner = null; scanCallback = null
        try { if (oldCallback != null) oldScanner?.stopScan(oldCallback) }
        catch (_: RuntimeException) { /* Permission revocation or adapter shutdown must not prevent cleanup. */ }
    }

    override fun connect(radioId: String, listener: TrackerRadio.Listener): TrackerRadio.Link {
        require(availability() == RadioAvailability.AVAILABLE && BluetoothAdapter.checkBluetoothAddress(radioId))
        return NativeLink(radioId, listener)
    }

    private inner class NativeLink(radioId: String, private val listener: TrackerRadio.Listener) : TrackerRadio.Link {
        private var gatt: BluetoothGatt? = null
        private var closed = false
        private var pending: String? = "connect"
        private var tx: BluetoothGattCharacteristic? = null
        private var cccd: BluetoothGattDescriptor? = null
        private var ready = false
        private val callbacks = object : BluetoothGattCallback() {
            private fun dispatch(source: BluetoothGatt, action: () -> Unit) {
                main.post { if (!closed && source === gatt) action() }
            }
            override fun onConnectionStateChange(source: BluetoothGatt, status: Int, newState: Int) = dispatch(source) {
                if (status != BluetoothGatt.GATT_SUCCESS) fail("Bluetooth connection failed ($status). Retry.")
                else if (newState == BluetoothProfile.STATE_CONNECTED && pending == "connect") {
                    pending = null; listener.connected()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    close(); listener.disconnected()
                }
            }
            override fun onServicesDiscovered(source: BluetoothGatt, status: Int) = dispatch(source) {
                if (pending != "discover") return@dispatch
                pending = null
                if (status != BluetoothGatt.GATT_SUCCESS) { fail("Bluetooth service discovery failed ($status). Retry."); return@dispatch }
                // Use one complete, supported service. Prefer Transfer when both are available.
                val characteristic = listOf(TrackerServices.TRANSFER to TRANSFER_TX, TrackerServices.QORVO to QORVO_TX)
                    .asSequence().mapNotNull { (service, characteristic) -> source.getService(service)?.getCharacteristic(characteristic) }
                    .firstOrNull { candidate -> candidate.getDescriptor(CCCD) != null &&
                        candidate.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 }
                if (characteristic == null) { fail("This tracker lacks a supported notification service."); return@dispatch }
                tx = characteristic; cccd = characteristic.getDescriptor(CCCD)
                listener.servicesDiscovered()
            }
            override fun onDescriptorWrite(source: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = dispatch(source) {
                if (pending != "subscribe" || descriptor !== cccd) return@dispatch
                pending = null
                if (status != BluetoothGatt.GATT_SUCCESS) { fail("Bluetooth notification setup failed ($status). Retry."); return@dispatch }
                ready = true; listener.notificationsReady()
            }
            override fun onReadRemoteRssi(source: BluetoothGatt, rssi: Int, status: Int) = dispatch(source) {
                if (pending != "rssi") return@dispatch
                pending = null
                listener.rssi(if (status == BluetoothGatt.GATT_SUCCESS) rssi else null)
            }
            @Deprecated("Used on API 26–32")
            override fun onCharacteristicChanged(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < 33) deliverNotification(source, characteristic, characteristic.value?.clone())
            }
            override fun onCharacteristicChanged(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                deliverNotification(source, characteristic, value.clone())
            }
            private fun deliverNotification(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray?) = dispatch(source) {
                // The workflow ignores unknown firmware data. Bound it before crossing the transport seam.
                if (ready && characteristic === tx && value != null && value.size in 1..512) listener.notification(value)
            }
            override fun onServiceChanged(source: BluetoothGatt) = dispatch(source) {
                fail("Tracker services changed. Reconnect before finding.")
            }
        }
        init {
            val adapter = manager?.adapter ?: error("Bluetooth unavailable")
            gatt = adapter.getRemoteDevice(radioId).connectGatt(context, false, callbacks, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) main.post { if (!closed) fail("Bluetooth connection could not start. Retry.") }
        }
        private fun fail(message: String) {
            if (closed) return
            close(); listener.failed(message)
        }
        private fun begin(operation: String): BluetoothGatt? {
            if (closed) return null
            if (pending != null) { fail("Bluetooth operation overlapped. Reconnect before finding."); return null }
            val source = gatt ?: run { fail("Bluetooth connection is unavailable. Retry."); return null }
            pending = operation
            return source
        }
        override fun discoverServices() {
            val source = begin("discover") ?: return
            try { if (!source.discoverServices()) fail("Bluetooth service discovery could not start. Retry.") }
            catch (_: RuntimeException) { fail("Bluetooth service discovery failed. Check permission and retry.") }
        }
        @Suppress("DEPRECATION")
        override fun subscribe() {
            val source = begin("subscribe") ?: return
            try {
                val characteristic = tx ?: error("Missing characteristic")
                val descriptor = cccd ?: error("Missing descriptor")
                if (!source.setCharacteristicNotification(characteristic, true)) { fail("Bluetooth notifications could not start. Retry."); return }
                val value = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                val accepted = if (Build.VERSION.SDK_INT >= 33) source.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
                else { descriptor.value = value; source.writeDescriptor(descriptor) }
                if (!accepted) fail("Bluetooth notification setup could not start. Retry.")
            } catch (_: RuntimeException) { fail("Bluetooth notification setup failed. Check permission and retry.") }
        }
        override fun readRssi() {
            if (!ready) { fail("Bluetooth is not ready for signal readings. Reconnect."); return }
            val source = begin("rssi") ?: return
            try { if (!source.readRemoteRssi()) fail("Bluetooth signal reading could not start. Retry.") }
            catch (_: RuntimeException) { fail("Bluetooth signal reading failed. Check permission and retry.") }
        }
        override fun close() {
            if (closed) return
            closed = true; ready = false; pending = null; tx = null; cccd = null
            val source = gatt; gatt = null
            try { source?.disconnect() } catch (_: RuntimeException) { /* Adapter or permission may already be gone. */ }
            try { source?.close() } catch (_: RuntimeException) { /* Close remains idempotent. */ }
        }
    }

    companion object {
        private val TRANSFER_TX = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        private val QORVO_TX = UUID.fromString("2E939AF2-6A61-11ED-A1EB-0242AC120002")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        fun requiredPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31)
            // Nearby finding uses scan results as location hints. Do not assert neverForLocation or filter beacons.
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}
