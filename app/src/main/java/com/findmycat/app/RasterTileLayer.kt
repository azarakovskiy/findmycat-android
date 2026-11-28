package com.findmycat.app

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.mapsforge.core.graphics.Canvas
import org.mapsforge.core.graphics.TileBitmap
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.Point
import org.mapsforge.core.model.Rotation
import org.mapsforge.core.model.Tile
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.TileLayer
import org.mapsforge.map.layer.cache.InMemoryTileCache
import org.mapsforge.map.layer.download.DownloadJob
import org.mapsforge.map.layer.download.tilesource.TileSource
import org.mapsforge.map.model.MapViewPosition
import org.mapsforge.map.util.LayerUtil
import java.io.IOException
import java.time.Instant
import java.util.logging.Level
import java.util.logging.Logger

/** Mapsforge draws pixels; OkHttp alone owns HTTP freshness, validators and persistent bodies. */
class RasterTileLayer(position: MapViewPosition, private val source: TileSource,
                      private val client: OkHttpClient, private val now: () -> Instant) :
    TileLayer<DownloadJob>(InMemoryTileCache(0), position, AndroidGraphicFactory.INSTANCE.createMatrix(), source.hasAlpha(), false) {
    private val calls = mutableMapOf<DownloadJob, Call>()
    private val checked = mutableMapOf<DownloadJob, Instant>()
    private val failed = mutableSetOf<DownloadJob>()
    private var resumed = false
    private var closed = false

    @Synchronized override fun draw(bounds: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation) {
        if (closed || !resumed || zoom < source.zoomLevelMin || zoom > source.zoomLevelMax) return
        val visible = LayerUtil.getTilePositions(bounds, zoom, topLeft, displayModel.tileSize).map { createJob(it.tile) }.toSet()
        calls.keys.filter { it !in visible }.forEach { calls.remove(it)?.cancel() }
        checked.keys.retainAll(visible)
        failed.retainAll(visible)
        // These are the renderer's bounds, including its overdraw/square frame, not the physical view.
        // Keep current entries most recent before shrinking the existing bounded Mapsforge LRU.
        tileCache.setWorkingSet(visible)
        (tileCache as InMemoryTileCache).let { if (it.capacity != visible.size) it.setCapacity(visible.size) }
        visible.forEach { job ->
            // ponytail: throttle refresh and failed loads for one minute, but recover a lost decoded bitmap.
            // OkHttp still owns freshness and validators. Capacity holds this complete render working set.
            val throttled = checked[job]?.let { now().isBefore(it.plusSeconds(60)) } == true
            if (job !in calls && (!throttled || (!tileCache.containsKey(job) && job !in failed))) {
                checked[job] = now()
                failed.add(job)
                val request = Request.Builder().url(source.getTileUrl(job.tile)).apply {
                    source.userAgent?.let { header("User-Agent", it) }
                }.build()
                val call = client.newCall(request)
                calls[job] = call
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        synchronized(this@RasterTileLayer) {
                            if (calls[job] === call) {
                                calls.remove(job)
                                if (!call.isCanceled()) logger.log(Level.SEVERE, error.toString(), error)
                            }
                        }
                    }
                    override fun onResponse(call: Call, response: Response) {
                        var bitmap: TileBitmap? = null
                        try {
                            response.use {
                                if (!it.isSuccessful) throw IOException("Tile HTTP ${it.code}")
                                val body = it.body ?: throw IOException("Tile body missing")
                                // Bound compressed input as well as decoded tiles for the current render need.
                                if (body.source().request(2L * 1024 * 1024 + 1)) throw IOException("Tile body too large")
                                bitmap = AndroidGraphicFactory.INSTANCE.createTileBitmap(body.byteStream(), job.tile.tileSize, job.hasAlpha)
                                bitmap!!.scaleTo(job.tile.tileSize, job.tile.tileSize)
                            }
                            synchronized(this@RasterTileLayer) {
                                if (calls[job] === call && resumed && !closed && !call.isCanceled()) {
                                    tileCache.put(job, bitmap)
                                    failed.remove(job)
                                    requestRedraw()
                                }
                            }
                        } catch (error: IOException) {
                            if (!call.isCanceled()) logger.log(Level.WARNING, error.toString(), error)
                        } finally {
                            bitmap?.decrementRefCount()
                            synchronized(this@RasterTileLayer) { if (calls[job] === call) calls.remove(job) }
                        }
                    }
                })
            }
        }
        super.draw(bounds, zoom, canvas, topLeft, rotation)
    }

    @Synchronized fun onResume() {
        if (closed) return
        resumed = true
        checked.clear()
        requestRedraw()
    }

    @Synchronized fun onPause() {
        resumed = false
        calls.values.forEach { it.cancel() }
        calls.clear()
    }

    @Synchronized override fun onDestroy() {
        closed = true
        onPause()
        super.onDestroy()
    }

    override fun createJob(tile: Tile) = DownloadJob(tile, source)
    override fun isTileStale(tile: Tile, bitmap: TileBitmap) = false

    companion object { private val logger = Logger.getLogger(RasterTileLayer::class.java.name) }
}
