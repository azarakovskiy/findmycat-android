package com.findmycat.app

import android.app.Application
import android.location.Geocoder
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.tileprovider.tilesource.XYTileSource
import java.io.File

import java.util.concurrent.TimeUnit

open class FindMyCatApp : Application() {
    val io = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    val session: CloudSession by lazy { createSession() }
    open fun createSession() = CloudSession(SecureStore(File(noBackupFilesDir, "cloud-session")))
    open fun now(): java.time.Instant = java.time.Instant.now()
    override fun onCreate() {
        super.onCreate()
        Configuration.getInstance().apply {
            userAgentValue = "FindMyCat/0.1 (com.findmycat.app; https://github.com/azarakovskiy/findmycat-android)"
            osmdroidBasePath = File(cacheDir, "map")
            osmdroidTileCache = File(cacheDir, "map/tiles")
            expirationExtendedDuration = TimeUnit.DAYS.toMillis(7)
            tileDownloadThreads = 2
            tileDownloadMaxQueueSize = 16
        }
    }
    open fun createTileProvider(): MapTileProviderBase = MapTileProviderBasic(this,
        XYTileSource("OpenStreetMap", 0, 19, 256, ".png", arrayOf("https://tile.openstreetmap.org/"), "© OpenStreetMap contributors"))

    @Suppress("DEPRECATION")
    open fun geocode(latitude: Double, longitude: Double): String? {
        if (!Geocoder.isPresent()) return null
        val address = Geocoder(this).getFromLocation(latitude, longitude, 1)?.firstOrNull() ?: return null
        return listOfNotNull(address.locality?.takeIf { it.isNotBlank() }, address.adminArea?.takeIf { it.isNotBlank() })
            .distinct().joinToString(", ").takeIf { it.isNotBlank() }
    }
}
