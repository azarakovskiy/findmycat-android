package com.findmycat.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Platform permission queries only. No Android radio interoperability is asserted. */
@RunWith(RobolectricTestRunner::class)
class NearbyPermissionsTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test @Config(sdk = [28]) fun preAndroid12RequestsFineLocationAndFailsClosedOnDenial() {
        assertArrayEquals(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), AndroidTrackerRadio.requiredPermissions())
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertEquals(RadioAvailability.PERMISSION_REQUIRED, AndroidTrackerRadio(context).availability())
    }

    @Test @Config(sdk = [33]) fun Android12AndNewerRequireScanConnectAndLocationWithoutBeaconFilteringAssertion() {
        assertEquals(setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
            AndroidTrackerRadio.requiredPermissions().toSet())
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        assertEquals(RadioAvailability.PERMISSION_REQUIRED, AndroidTrackerRadio(context).availability())
    }

    @Test @Config(sdk = [28, 33]) fun MissingBleHardwareIsAnExplicitSupportedState() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        assertEquals(RadioAvailability.UNAVAILABLE, AndroidTrackerRadio(context).availability())
    }
}
