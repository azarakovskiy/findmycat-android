package com.findmycat.app

import android.app.Application
import android.location.Geocoder
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.download.tilesource.OnlineTileSource
import org.mapsforge.map.layer.download.tilesource.TileSource
import java.io.File


open class FindMyCatApp : Application() {
    val io = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    val session: CloudSession by lazy { createSession() }
    open fun createSession() = CloudSession(SecureStore(File(noBackupFilesDir, "cloud-session")))
    open fun now(): java.time.Instant = java.time.Instant.now()
    override fun onCreate() {
        super.onCreate()
        AndroidGraphicFactory.createInstance(this)
    }
    open fun createTileSource(): TileSource = OnlineTileSource(arrayOf("tile.openstreetmap.org"), 443)
        .setProtocol("https").setName("OpenStreetMap").setZoomLevelMax(19).setParallelRequestsLimit(2).apply {
            setUserAgent("FindMyCat/0.1 (com.findmycat.app; https://github.com/azarakovskiy/findmycat-android)")
            setFollowRedirects(false)
        }

    @Suppress("DEPRECATION")
    open fun geocode(latitude: Double, longitude: Double): String? {
        if (!Geocoder.isPresent()) return null
        val address = Geocoder(this).getFromLocation(latitude, longitude, 1)?.firstOrNull() ?: return null
        return listOfNotNull(address.locality?.takeIf { it.isNotBlank() }, address.adminArea?.takeIf { it.isNotBlank() })
            .distinct().joinToString(", ").takeIf { it.isNotBlank() }
    }
}
