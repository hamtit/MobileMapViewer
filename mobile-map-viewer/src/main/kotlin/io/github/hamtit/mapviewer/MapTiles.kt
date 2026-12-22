package io.github.hamtit.mapviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.http.HttpResponseCache
import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

// Position of a tile in the zoom / column / row pyramid.
internal data class TileKey(val z: Int, val x: Int, val y: Int)

// A decoded tile; relief is the shaded terrain under the coarsest zooms, and buildings are in the finest only.
// build: the address it was read from, which tells apart builds of the map data.
internal class MapTile(val key: TileKey, val build: String, val vector: VectorTile, val relief: Bitmap?, val buildings: BuildingMesh?) {
    // Stands for its contents without holding on to them.
    val id get() = key to build
}

/**
 * Where the map data comes from: vector tiles in the OpenMapTiles schema with zooms up to 14, over HTTPS.
 *
 * @param tileJson the address of the TileJSON that names the tiles
 * @param attribution the credit that the app must show on or next to the map
 * @param relief the address of shaded terrain images for zooms up to 6, with {z}, {x} and {y}; null for none
 * @param tileHosts the hosts (with the port, if any) that the TileJSON may send requests to; by default only its own
 */
public class MapSource(
    public val tileJson: String,
    public val attribution: String,
    public val relief: String? = null,
    tileHosts: Set<String>? = null,
) {
    private val hosts: Set<String>

    init {
        require(tileJson.startsWith("https://") && relief?.startsWith("https://") != false) { "map data must come over HTTPS" }
        hosts = tileHosts?.toSet() ?: setOf(URL(tileJson).authority)
    }

    // A bad TileJSON cannot send requests elsewhere.
    internal fun allows(url: String): Boolean {
        val u = try { URL(url) } catch (_: Exception) { return false }
        return u.protocol == "https" && u.userInfo == null && u.authority in hosts &&
            "{z}" in url && "{x}" in url && "{y}" in url
    }

    public companion object {
        /** [OpenFreeMap](https://openfreemap.org), which needs no key. */
        @JvmField
        public val OPEN_FREE_MAP: MapSource = MapSource(
            tileJson = "https://tiles.openfreemap.org/planet",
            attribution = "© OpenFreeMap © OpenMapTiles © OpenStreetMap contributors",
            relief = "https://tiles.openfreemap.org/natural_earth/ne2sr/{z}/{x}/{y}.png",
        )
    }
}

// Fetches and decodes tiles.
internal object MapTiles {
    // The TileJSON is about 20 KB and the densest tiles are a few MB; anything far larger is not one.
    private const val MAX_TILEJSON = 256 * 1024
    private const val MAX_TILE = 8 * 1024 * 1024
    private const val DAY = 24 * 60 * 60 * 1000L
    private const val TEN_MINUTES = 10 * 60 * 1000L
    // For the whole of one download, so that a server that only trickles does not hold up the others.
    private const val DEADLINE = 60_000L
    private const val MAX_RELIEF_SIDE = 1024
    // Relief is drawn below zoom 7 only.
    private const val MAX_RELIEF_ZOOM = 6
    const val MAX_ZOOM = 14

    // When a lost tile may next cause a lookup, by TileJSON.
    private val recoverAt = HashMap<String, Long>()

    // The tile URL can carry a build stamp (weekly at OpenFreeMap), so it is read from the TileJSON once a day.
    // The last valid one is kept so a map opened offline can still show tiles from the HTTP cache.
    // gone: a URL that lost a tile, which suggests it is out of date. It is looked up again at once,
    // but whether or not that works, not again for ten minutes.
    // Blocks: call off the main thread. Null when neither is available.
    @Synchronized fun tileUrl(context: Context, source: MapSource, gone: String? = null): String? {
        val prefs = context.getSharedPreferences("mobile_map_viewer", Context.MODE_PRIVATE)
        val key = source.tileJson
        val saved = prefs.getString("tiles $key", null)?.takeIf(source::allows)
        val now = System.currentTimeMillis()
        if (gone == null) {
            if (saved != null && now - prefs.getLong("tilesAt $key", 0) in 0 until DAY) return saved
        } else {
            if (saved != null && saved != gone) return saved
            val uptime = SystemClock.elapsedRealtime()
            if (uptime < (recoverAt[key] ?: 0)) return saved
            recoverAt[key] = uptime + TEN_MINUTES
        }
        val fresh = try {
            JSONObject(String(fetch(key, MAX_TILEJSON, cached = gone == null))).getJSONArray("tiles").getString(0)
        } catch (_: Exception) { null }?.takeIf(source::allows)
        if (fresh != null) prefs.edit().putString("tiles $key", fresh).putLong("tilesAt $key", now).apply()
        return fresh ?: saved
    }

    private fun address(template: String, key: TileKey) =
        template.replace("{z}", "${key.z}").replace("{x}", "${key.x}").replace("{y}", "${key.y}")

    // Blocks; throws when the tile cannot be had right now, FileNotFoundException if it is gone.
    fun load(source: MapSource, url: String, key: TileKey, style: List<StyleLayer>): MapTile {
        val vector = VectorTile.decode(fetch(address(url, key), MAX_TILE), style, key.z)
        val relief = if (key.z > MAX_RELIEF_ZOOM || source.relief == null) null else try {
            image(fetch(address(source.relief, key), MAX_TILE))
        } catch (_: IOException) { null }
        val solid = style.indexOfFirst { it.type == "fill-extrusion" }
        val buildings = if (key.z < MAX_ZOOM || solid < 0) null else BuildingMesh.build(vector.layers[solid], style[solid])
        // Only the mesh is drawn.
        if (solid >= 0) vector.layers[solid] = emptyList()
        return MapTile(key, url, vector, relief, buildings)
    }

    // Null when it is not an image of a plausible size, which is checked before its pixels take memory.
    private fun image(bytes: ByteArray): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        if (size.outWidth !in 1..MAX_RELIEF_SIDE || size.outHeight !in 1..MAX_RELIEF_SIDE) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    // Tiles with nothing in them (open sea) are served as 200 too, so any other answer is a failure.
    // A connection whose body was read to its end is left open, so that the next request reuses it
    // instead of a new TLS handshake; any other is closed.
    private fun fetch(url: String, limit: Int, cached: Boolean = true): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        var complete = false
        val end = SystemClock.elapsedRealtime() + DEADLINE
        try {
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            if (!cached) c.setRequestProperty("Cache-Control", "no-cache")
            when (val code = c.responseCode) {
                200 -> {}
                404 -> throw FileNotFoundException(url)
                else -> throw IOException("HTTP $code")
            }
            val bytes = c.inputStream.use { read(it, limit, end) }
            complete = true
            return bytes
        } finally {
            if (!complete) c.disconnect()
        }
    }

    // InputStream.readNBytes needs API 33.
    private fun read(from: InputStream, limit: Int, end: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > limit) throw IOException("too large")
            out.write(buffer, 0, n)
            if (SystemClock.elapsedRealtime() > end) throw IOException("too slow")
        }
    }

    // Tiles are served with a long max-age, so the platform HTTP cache keeps revisits offline and quick.
    fun installCache(context: Context, bytes: Long) {
        if (HttpResponseCache.getInstalled() == null) {
            try {
                HttpResponseCache.install(File(context.cacheDir, "http"), bytes)
            } catch (_: IOException) {}
        }
    }
}
