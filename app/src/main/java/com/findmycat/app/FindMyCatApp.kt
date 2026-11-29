package com.findmycat.app

import android.app.Application
import android.location.Geocoder
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.download.tilesource.OnlineTileSource
import org.mapsforge.map.layer.download.tilesource.TileSource
import java.io.File


open class FindMyCatApp : Application() {
    val io = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    val session: CloudSession by lazy { createSession() }
    val associations: TrackerAssociations by lazy { createAssociations() }
    // Operation outcomes outlive Activities and stay separate from live connection messages.
    @Volatile var accountNotice: Pair<String, String>? = null
    // Separate from cloud traffic: no cookie jar, authentication or shared response cache.
    val tileClient: OkHttpClient by lazy {
        OkHttpClient.Builder().cache(Cache(File(cacheDir, "raster-http"), 64L * 1024 * 1024))
            .dispatcher(Dispatcher().apply { maxRequests = 2; maxRequestsPerHost = 2 })
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val control = response.cacheControl
                if (response.code == 200 && control.maxAgeSeconds == -1 && response.header("Expires") == null &&
                    !control.noCache && !control.noStore) {
                    // OSM's minimum fallback only when the server supplies no freshness metadata.
                    response.newBuilder().addHeader("Cache-Control", "max-age=604800").build()
                } else response
            }.build()
    }
    open fun createSession() = CloudSession(SecureStore(File(noBackupFilesDir, "cloud-session")))
    open fun createAssociations() = TrackerAssociations(SecureStore(File(noBackupFilesDir, "tracker-associations")))
    open fun createRemoteCommands(scope: String): RemoteCommands {
        val name = java.security.MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return RemoteCommands(SecureStore(File(noBackupFilesDir, "remote-$name")))
    }
    open fun now(): java.time.Instant = java.time.Instant.now()
    override fun onCreate() {
        super.onCreate()
        // The app supports pan and zoom, not rotating the map. Avoid a square overdraw bitmap on wide screens.
        org.mapsforge.core.util.Parameters.SQUARE_FRAME_BUFFER = false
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
