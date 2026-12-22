package io.github.hamtit.mapviewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

/** A place on the earth, in degrees. */
public data class LatLon(val lat: Double, val lon: Double)

/** A box on the map, in degrees. */
public data class MapBounds(val south: Double, val west: Double, val north: Double, val east: Double) {
    public operator fun contains(p: LatLon): Boolean = p.lat in south..north && p.lon in west..east
}

// Web Mercator, 0..1 across the world from its north-west corner.
internal fun mercatorX(lon: Double) = (lon + 180) / 360
internal fun mercatorY(lat: Double) = (1 - asinh(tan(Math.toRadians(lat))) / PI) / 2
internal fun mercatorLon(x: Double) = x * 360 - 180
internal fun mercatorLat(y: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
private const val EARTH = 40075016.686

// Map pixels per meter on the ground at a latitude.
internal fun perMeter(world: Double, lat: Double) = world / (EARTH * cos(Math.toRadians(lat)))

// Map size in pixels at a zoom, counted as MapLibre does (512 dp tiles).
internal fun worldSize(zoom: Double, density: Float) = 512.0 * density * 2.0.pow(zoom)

// The zoom of the tiles drawn at a camera zoom.
internal fun tileZoom(zoom: Double) = floor(zoom).toInt().coerceIn(0, MapTiles.MAX_ZOOM)

// Where the map is seen from, with MapLibre's geometry: a 36.87 degree lens aimed at the map's center.
// "Ground" is map pixels from the center, x to the east and y to the south. "Turned" is the same with
// the bearing applied, so that x runs along the screen. "Screen" is pixels from the view's corner.
internal class MapCamera(
    val x: Double, val y: Double, val zoom: Double, val bearing: Double, val pitch: Double,
    val width: Int, val height: Int, val density: Float,
) {
    val world = worldSize(zoom, density)
    val flat = bearing == 0.0 && pitch == 0.0
    // Screen pixels per meter on the ground at the center.
    val perMeter = perMeter(world, mercatorLat(y))
    // The center in map pixels. Seen from straight above it is set to whole pixels, which keeps
    // pieces painted for this very zoom sharp.
    val centerX = if (flat) Math.round(x * world) + width % 2 / 2.0 else x * world
    val centerY = if (flat) Math.round(y * world) + height % 2 / 2.0 else y * world
    // From the lens to the map's center.
    val distance = 1.5 * height
    private val cosB = cos(Math.toRadians(bearing))
    private val sinB = sin(Math.toRadians(bearing))
    val cosP = cos(Math.toRadians(pitch))
    val sinP = sin(Math.toRadians(pitch))
    // How far away the farthest ground in view is.
    private val far = distance - groundRow(0.0) * sinP

    fun turnedX(gx: Double, gy: Double) = gx * cosB + gy * sinB
    fun turnedY(gx: Double, gy: Double) = gy * cosB - gx * sinB
    fun groundX(tx: Double, ty: Double) = tx * cosB - ty * sinB
    fun groundY(tx: Double, ty: Double) = tx * sinB + ty * cosB

    // Distance from the lens along its axis. Not above zero: behind the lens.
    fun depth(ty: Double) = distance - ty * sinP
    fun screenX(tx: Double, ty: Double) = width / 2.0 + tx * distance / depth(ty)
    fun screenY(ty: Double) = height / 2.0 + ty * cosP * distance / depth(ty)

    // The turned y seen at a screen y. MAX_PITCH keeps the horizon out of view.
    private fun groundRow(sy: Double): Double {
        val v = sy - height / 2.0
        return v * distance / (distance * cosP + v * sinP)
    }

    // The ground seen at a point of the screen.
    fun ground(sx: Double, sy: Double): DoubleArray {
        val ty = groundRow(sy)
        val tx = (sx - width / 2.0) * depth(ty) / distance
        return doubleArrayOf(groundX(tx, ty), groundY(tx, ty))
    }

    // Corners of the ground in view, clockwise from the screen's top left.
    private val corners = if (height == 0) emptyList() else listOf(
        ground(0.0, 0.0), ground(width.toDouble(), 0.0), ground(width.toDouble(), height.toDouble()), ground(0.0, height.toDouble()),
    )
    val left = corners.minOfOrNull { it[0] } ?: 0.0
    val right = corners.maxOfOrNull { it[0] } ?: 0.0
    val top = corners.minOfOrNull { it[1] } ?: 0.0
    val bottom = corners.maxOfOrNull { it[1] } ?: 0.0

    // Whether the view, grown by margin, touches a rectangle of the ground.
    fun sees(x0: Double, y0: Double, x1: Double, y1: Double, margin: Double = 0.0): Boolean {
        if (x1 < left - margin || x0 > right + margin || y1 < top - margin || y0 > bottom + margin) return false
        for (i in corners.indices) {
            val (ax, ay) = corners[i]
            val (bx, by) = corners[(i + 1) % corners.size]
            // Points into the view, as the corners run clockwise.
            val nx = ay - by
            val ny = bx - ax
            val inmost = ((if (nx > 0) x1 else x0) - ax) * nx + ((if (ny > 0) y1 else y0) - ay) * ny
            if (inmost < -margin * hypot(nx, ny)) return false
        }
        return true
    }

    // The same for something that stands on that rectangle, tall map pixels high.
    fun seesTall(x0: Double, y0: Double, x1: Double, y1: Double, tall: Double): Boolean {
        // From the lens, its top covers the ground that the rectangle does when stretched away from below the lens.
        val lens = distance * cosP
        val k = lens / (lens - min(tall, lens * 0.9))
        val cx = groundX(0.0, distance * sinP)
        val cy = groundY(0.0, distance * sinP)
        return sees(
            min(x0, cx + (x0 - cx) * k), min(y0, cy + (y0 - cy) * k),
            max(x1, cx + (x1 - cx) * k), max(y1, cy + (y1 - cy) * k),
        )
    }

    // How many times farther than the center the nearest part of a rectangle of the ground is.
    fun nearest(x0: Double, y0: Double, x1: Double, y1: Double) =
        depth(max(max(turnedY(x0, y0), turnedY(x1, y0)), max(turnedY(x0, y1), turnedY(x1, y1)))) / distance

    val bounds: MapBounds
        get() = MapBounds(
            mercatorLat((y + bottom / world).coerceIn(0.0, 1.0)), mercatorLon((x + left / world).coerceIn(0.0, 1.0)),
            mercatorLat((y + top / world).coerceIn(0.0, 1.0)), mercatorLon((x + right / world).coerceIn(0.0, 1.0)),
        )

    // How much of the room around the center a circle on the ground takes up at the most; 1 just fits.
    fun fill(radius: Double, roomX: Double, roomY: Double): Double {
        if (depth(radius) < distance / 10) return Double.POSITIVE_INFINITY
        var most = 0.0
        for (i in 0 until 32) {
            val a = i * PI / 16
            val tx = radius * cos(a)
            val ty = radius * sin(a)
            most = max(most, max(abs(screenX(tx, ty) - width / 2.0) / roomX, abs(screenY(ty) - height / 2.0) / roomY))
        }
        return most
    }

    // Ground x, y and height, all in map pixels, to OpenGL clip space. Column by column.
    fun matrix(): FloatArray {
        val near = distance / 50
        // A little beyond the farthest ground, so that it is not cut off by rounding.
        val far = far * 1.01
        val sx = 2 * distance / width
        val sy = -2 * distance / height
        val a = (far + near) / (far - near)
        // What x, y and height each add to: x right, y down the screen, depth.
        fun column(tx: Double, down: Double, depth: Double) =
            floatArrayOf((tx * sx).toFloat(), (down * sy).toFloat(), (depth * a).toFloat(), depth.toFloat())
        return column(cosB, -sinB * cosP, sinB * sinP) +
            column(sinB, cosB * cosP, -cosB * sinP) +
            column(0.0, -sinP, -cosP) +
            floatArrayOf(0f, 0f, (distance * a - 2 * far * near / (far - near)).toFloat(), distance.toFloat())
    }

    companion object {
        // MapLibre's own limit.
        const val MAX_PITCH = 60.0
    }
}
