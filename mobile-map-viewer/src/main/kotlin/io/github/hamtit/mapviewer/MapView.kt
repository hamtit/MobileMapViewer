package io.github.hamtit.mapviewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PointF
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.OverScroller
import java.io.FileNotFoundException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A circle that lies on the ground.
 *
 * @param radius in meters
 * @param center the middle; null keeps it at the middle of the view while the map moves under it
 * @param strokeWidth in dp
 */
public data class MapCircle(
    val radius: Double,
    val strokeColor: Int,
    val fillColor: Int = (strokeColor and 0xFFFFFF) or (0x40 shl 24),
    val center: LatLon? = null,
    val strokeWidth: Float = 2f,
)

/**
 * A map that can be moved, zoomed, turned and tilted, drawn without a map library.
 *
 * Call [load] to have it show something, [onResume] and [onPause] as the screen comes and goes, and [destroy]
 * when it is done with. While paused it keeps only the picture in view and reads the tiles again on return. The app has to show the [MapSource.attribution] itself. Use it on the main thread only,
 * which is also where the callbacks arrive.
 */
// Background threads paint the ground as square bitmaps for one exact zoom; a frame only sets those in
// perspective, stands the buildings on them and draws the labels on top (see MapRenderer). Nothing runs
// while it is still.
public class MapView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : GLSurfaceView(context, attrs) {
    /** The camera has moved, whoever moved it. */
    public var onCamera: () -> Unit = {}
    /** The user moves or zooms the map, as opposed to tapping it. */
    public var onGesture: () -> Unit = {}
    /** The tilt is about to change. */
    public var onTilt: () -> Unit = {}
    /** The map has come to rest after a turn or a touch. A fling may still be under way. */
    public var onRest: () -> Unit = {}
    /** The user changes the zoom. Not called at the limits, where nothing changes. */
    public var onZoom: () -> Unit = {}
    /** The map itself has come on screen for the first time. Called once per view, not for every [load]. */
    public var onShown: () -> Unit = {}
    /** The user has tapped a place. */
    public var onTap: (LatLon) -> Unit = {}

    /** Whether the user zooms about the middle of the view, for a pin fixed there, and not about the fingers. */
    public var zoomAtCenter: Boolean = false

    private val density = resources.displayMetrics.density
    private var x = 0.5
    private var y = 0.5
    /** From [MIN_ZOOM] to [MAX_ZOOM], counted as MapLibre does. */
    public var zoom: Double = MIN_ZOOM
        private set
    /** Degrees clockwise from north that is up on the screen, -180..180. */
    public var bearing: Double = 0.0
        private set
    /** Degrees from straight down, up to [MAX_PITCH]. */
    public var pitch: Double = 0.0
        private set
    private var camera = look(x, y, zoom)
    /** The place in the middle of the view. */
    public val center: LatLon get() = LatLon(mercatorLat(y), mercatorLon(x))
    /** A box around all that is in view. */
    public val bounds: MapBounds get() = camera.bounds
    /** Drawn in this order over the ground and the buildings, below the names. */
    public var circles: List<MapCircle> = emptyList()
        set(value) {
            field = value.toList()
            show()
        }

    /** Where a place is in the view, in pixels; it may be outside. Null when it is too far behind the lower edge. */
    public fun toScreen(place: LatLon): PointF? {
        val gx = mercatorX(place.lon) * camera.world - camera.centerX
        val gy = mercatorY(place.lat) * camera.world - camera.centerY
        val ty = camera.turnedY(gx, gy)
        if (camera.depth(ty) <= camera.distance * 0.1) return null
        return PointF(camera.screenX(camera.turnedX(gx, gy), ty).toFloat(), camera.screenY(ty).toFloat())
    }

    /** The place on the ground at a point of the view, in pixels. The view must have been laid out. */
    public fun toPlace(x: Float, y: Float): LatLon {
        val (gx, gy) = camera.ground(x.toDouble(), y.toDouble())
        return LatLon(
            mercatorLat(((camera.centerY + gy) / camera.world).coerceIn(0.0, 1.0)),
            mercatorLon(((camera.centerX + gx) / camera.world).coerceIn(0.0, 1.0)),
        )
    }

    private fun look(x: Double, y: Double, zoom: Double) = MapCamera(x, y, zoom, bearing, pitch, width, height, density)

    // Which square of a sheet: level 0 are PIECE map pixels wide, level 1 twice that, for the distance.
    private data class PieceKey(val level: Int, val i: Int, val j: Int)

    // All the pieces painted for one zoom. Only the newest is added to; older ones show through until it covers the view.
    private class Sheet(val zoom: Double, val world: Double) {
        val pieces = HashMap<PieceKey, Piece>()
        val pending = ConcurrentHashMap.newKeySet<PieceKey>()
    }

    private val sheets = ArrayList<Sheet>()
    // Where tiles come from, and the address they have there now.
    private class Origin(val source: MapSource, val url: String)
    private var origin: Origin? = null
    private var assets: MapStyle? = null
    private val tiles = LruCache<TileKey, MapTile>(SPARE_TILES)
    // The tiles that the view and the ring around it use now. Loads still queued for others are dropped.
    @Volatile private var needed = emptySet<TileKey>()
    private val loading = ConcurrentHashMap.newKeySet<TileKey>()
    // When each tile that failed may be tried again.
    private val retryAt = HashMap<TileKey, Long>()

    private var labels: LabelSet? = null
    // What the labels were chosen for.
    private var labelCamera: MapCamera? = null
    private var labelTiles = emptySet<Pair<TileKey, String>>()
    private var labelTime = 0L
    private var placing = false

    private val handler = Handler(Looper.getMainLooper())
    // Apart, so that putting off the labels does not cancel a retry.
    private val retryLater = Runnable { plan() }
    private val labelLater = Runnable { plan() }
    private fun pool(threads: Int) = Executors.newFixedThreadPool(threads) { job ->
        // Just below the UI thread; BACKGROUND would confine work the user is waiting for to the slow cores.
        Thread { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE); job.run() }
    }
    private val loaders = pool(4)
    private val painters = pool((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 3))
    private val placer = pool(1)
    private var destroyed = false
    private var paused = false

    private val renderer = MapRenderer(
        density, ::requestRender,
        onShown = { handler.post { onShown() } },
        onLost = {
            handler.post {
                sheets.clear()
                // Buildings are kept by the GPU alone, so their tiles are read again, from the HTTP cache.
                tiles.evictAll()
                plan()
                show()
            }
        },
    )

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(MapRenderer.Config)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private var loads = 0

    /**
     * Starts showing the map in the bundled style. Until then it is blank but can be moved. Can be called again,
     * to try once more or to change what is shown.
     *
     * @param language of the names, where the map data has it
     * @param done whether tiles can now be asked for; false when their address could not be found out. The map is
     *   not on screen yet then ([onShown] tells, but only for the first map of this view), and offline it stays blank where nothing is cached. Tiles that fail
     *   are tried again by themselves. Not called once [destroy] or another load has been called.
     * @throws IllegalArgumentException if [language] is not the name of one
     */
    @JvmOverloads
    public fun load(
        source: MapSource = MapSource.OPEN_FREE_MAP,
        language: String = Locale.getDefault().language.ifEmpty { "en" },
        done: (Boolean) -> Unit = {},
    ) {
        MapStyle.check(language)
        val app = context.applicationContext
        load(source, done) { MapStyle.bundled(app, language) }
    }

    /** The same in another style. */
    @JvmOverloads
    public fun load(style: MapStyle, source: MapSource = MapSource.OPEN_FREE_MAP, done: (Boolean) -> Unit = {}): Unit =
        load(source, done) { style }

    private fun load(source: MapSource, done: (Boolean) -> Unit, style: () -> MapStyle) {
        val id = ++loads
        val app = context.applicationContext
        run(loaders) {
            val url = MapTiles.tileUrl(app, source)
            val assets = if (url == null) null else try {
                style()
            } catch (e: Exception) {
                Log.e("MobileMapViewer", "map style", e)
                null
            }
            handler.post {
                if (destroyed || id != loads) return@post
                val ready = url != null && assets != null
                if (ready) start(Origin(source, url), assets)
                done(ready)
            }
        }
    }

    // Counts the maps started, so that results meant for an earlier one can be told apart.
    private var epoch = 0

    private fun start(from: Origin, assets: MapStyle) {
        epoch++
        if (this.assets != null) {
            // Tiles are sorted by the style's layers, so none can be used with another. What is still
            // being loaded or painted for the old style is dropped when it arrives.
            sheets.clear()
            tiles.evictAll()
            loading.clear()
            retryAt.clear()
            labels = null
            labelCamera = null
            labelTiles = emptySet()
        }
        origin = from
        this.assets = assets
        plan()
        show()
    }

    /** Puts a place in the middle of the view at once. */
    @JvmOverloads
    public fun moveTo(target: LatLon, zoom: Double = this.zoom) {
        stop()
        move(mercatorX(target.lon), mercatorY(target.lat), zoom)
    }

    private fun move(x: Double, y: Double, zoom: Double) {
        this.x = x.coerceIn(0.0, 1.0)
        this.y = y.coerceIn(0.0, 1.0)
        this.zoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        moved()
    }

    /** Turns and tilts at once. For the angles see [MapView.bearing] and [MapView.pitch]. */
    public fun turn(bearing: Double, pitch: Double) {
        this.bearing = Math.IEEEremainder(bearing, 360.0)
        this.pitch = pitch.coerceIn(0.0, MAX_PITCH)
        moved()
    }

    private fun moved() {
        camera = look(x, y, zoom)
        onCamera()
        plan()
        show()
    }

    /**
     * How much of the room around the middle of the view a circle there takes up at the most; 1 just fits.
     *
     * @param radius in meters
     * @param roomX pixels free to the left and right of the middle
     * @param roomY pixels free above and below it
     */
    public fun circleFill(radius: Double, roomX: Double, roomY: Double): Double = camera.fill(radius * camera.perMeter, roomX, roomY)

    // --- Moving ---

    private var animation: ValueAnimator? = null
    // Where the animation is going, so that is drawn rather than what passes by.
    private var aim: DoubleArray? = null
    private var arrival: ((Boolean) -> Unit)? = null
    private val scroller = OverScroller(context)
    private var touched = false

    /**
     * Glides to a place, or jumps if it is far off.
     *
     * @param done whether it arrived. It does not when a touch or a newer move cuts it short, or the
     *   target is off the map (near the poles).
     */
    @JvmOverloads
    public fun animateTo(target: LatLon, zoom: Double = this.zoom, done: (Boolean) -> Unit = {}) {
        animateTo(mercatorX(target.lon), mercatorY(target.lat), zoom, done)
    }

    private fun animateTo(toX: Double, toY: Double, zoom: Double, done: (Boolean) -> Unit) {
        stop()
        val fromX = x
        val fromY = y
        val fromZoom = this.zoom
        val toZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        arrival = done
        // Nothing useful could be shown on the way to somewhere far off, so that is a jump.
        val screens = max(abs(toX - fromX), abs(toY - fromY)) * camera.world / max(1, max(width, height))
        if (screens > 3 || abs(toZoom - fromZoom) > 4) {
            move(toX, toY, toZoom)
            arrive(x == toX && y == toY)
            return
        }
        aim = doubleArrayOf(toX, toY, toZoom)
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                if (t < 1f) move(fromX + (toX - fromX) * t, fromY + (toY - fromY) * t, fromZoom + (toZoom - fromZoom) * t)
                else {
                    animation = null
                    aim = null
                    move(toX, toY, toZoom)
                    arrive(x == toX && y == toY)
                }
            }
            start()
        }
    }

    private fun arrive(reached: Boolean) {
        val done = arrival
        arrival = null
        done?.invoke(reached)
    }

    private fun stop() {
        scroller.forceFinished(true)
        removeCallbacks(fling)
        val running = animation
        animation = null
        aim = null
        running?.removeAllUpdateListeners()
        running?.cancel()
        arrive(false)
    }

    // One tilt may be several: an animation cut short by fingers that go on tilting.
    private var tiltOpen = false
    private fun tiltStarts() {
        // A zoom that is under way decides for itself.
        if (tiltOpen || animation != null) return
        tiltOpen = true
        onTilt()
    }
    private fun rest() {
        if (touched || turning != null) return
        tiltOpen = false
        onRest()
    }
    /** Whether the map is being turned or tilted right now. */
    public val isTurning: Boolean get() = turning != null || touched && tilting

    private var turning: ValueAnimator? = null

    /** Turns and tilts smoothly on the spot, which leaves a move that is under way alone. */
    public fun animateTurn(bearing: Double, pitch: Double) {
        turning?.cancel()
        val fromBearing = this.bearing
        val fromPitch = this.pitch
        // The shorter way round.
        val by = Math.IEEEremainder(bearing - fromBearing, 360.0)
        if (pitch != fromPitch) tiltStarts()
        turning = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                // Ends on the numbers themselves: exactly north and level is drawn sharper.
                if (t < 1f) turn(fromBearing + by * t, fromPitch + (pitch - fromPitch) * t)
                else {
                    turning = null
                    turn(bearing, pitch)
                    rest()
                }
            }
            start()
        }
    }

    private val fling = object : Runnable {
        var lastX = 0
        var lastY = 0
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            // Along the screen as it is at the center.
            val tx = (scroller.currX - lastX).toDouble()
            val ty = (scroller.currY - lastY) / camera.cosP
            lastX = scroller.currX
            lastY = scroller.currY
            move(x + camera.groundX(tx, ty) / camera.world, y + camera.groundY(tx, ty) / camera.world, zoom)
            postOnAnimation(this)
        }
    }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaled = true
            stop()
            onGesture()
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val before = zoom
            val to = (zoom + log2(detector.scaleFactor.toDouble())).coerceIn(MIN_ZOOM, MAX_ZOOM)
            val (toX, toY) = zoomed(to, detector.focusX, detector.focusY)
            move(toX, toY, to)
            if (zoom != before) onZoom()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (paired || scaled) return true
            onGesture()
            // The ground under the finger stays there.
            val (fromX, fromY) = camera.ground(e2.x.toDouble() + dx, e2.y.toDouble() + dy)
            val (toX, toY) = camera.ground(e2.x.toDouble(), e2.y.toDouble())
            move(x + (fromX - toX) / camera.world, y + (fromY - toY) / camera.world, zoom)
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (paired || scaled) return true
            fling.lastX = 0
            fling.lastY = 0
            scroller.fling(0, 0, -vx.roundToInt(), -vy.roundToInt(), Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
            postOnAnimation(fling)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!paired) onTap(toPlace(e.x, e.y))
            return true
        }
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            // A double tap that turned into a drag has already zoomed.
            if (e.actionMasked != MotionEvent.ACTION_UP || paired || scaled) return true
            tapZoom(floor(zoom + 1.01), e.x, e.y)
            return true
        }
    })

    // The map's center after a zoom that keeps the ground at a point of the screen there.
    private fun zoomed(to: Double, atX: Float, atY: Float): DoubleArray {
        if (zoomAtCenter) return doubleArrayOf(x, y)
        // As many map pixels from the center before and after.
        val (gx, gy) = camera.ground(atX.toDouble(), atY.toDouble())
        val k = 1 / camera.world - 1 / worldSize(to, density)
        return doubleArrayOf(x + gx * k, y + gy * k)
    }

    private fun tapZoom(level: Double, atX: Float, atY: Float) {
        onGesture()
        val to = level.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (to == zoom) return
        onZoom()
        val (toX, toY) = zoomed(to, atX, atY)
        animateTo(toX.coerceIn(0.0, 1.0), toY.coerceIn(0.0, 1.0), to) {}
    }

    // Two fingers: a twist turns the map and a drag up or down together tilts it, both on the spot.
    // Whether this touch has had two fingers, and whether it has zoomed, turned or tilted.
    private var paired = false
    private var scaled = false
    private var twisting = false
    private var tilting = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    // Where the two fingers came down, and their angle and height when last looked at.
    private val start = FloatArray(4)
    private var angle = 0.0
    private var level = 0f

    private fun angle(e: MotionEvent) = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble()))
    private fun level(e: MotionEvent) = (e.getY(0) + e.getY(1)) / 2

    private fun pair(e: MotionEvent) {
        paired = true
        turning?.cancel()
        turning = null
        for (i in 0..1) {
            start[2 * i] = e.getX(i)
            start[2 * i + 1] = e.getY(i)
        }
        angle = angle(e)
        level = level(e)
    }

    private fun twoFingers(e: MotionEvent) {
        val x0 = e.getX(0) - start[0]
        val y0 = e.getY(0) - start[1]
        val x1 = e.getX(1) - start[2]
        val y1 = e.getY(1) - start[3]
        if (!scaled && !twisting && !tilting) {
            // Side by side, and both going the same way up or down.
            val beside = abs(start[3] - start[1]) < abs(start[2] - start[0])
            if (beside && y0 * y1 > 0 && min(abs(y0), abs(y1)) > slop && abs(y0) > abs(x0) && abs(y1) > abs(x1)) {
                tilting = true
                level = level(e)
                tiltStarts()
            }
        }
        if (tilting) {
            turn(bearing, pitch - (level(e) - level) / density * TILT)
            level = level(e)
            return
        }
        val by = Math.IEEEremainder(angle(e) - angle, 360.0)
        // Harder to set off while zooming, as fingers never close quite straight.
        if (!twisting && abs(by) > if (scaled) 12 else 6) {
            twisting = true
            angle = angle(e)
        } else if (twisting) {
            turn(bearing - by, pitch)
            angle = angle(e)
        }
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                paired = false
                scaled = false
                twisting = false
                tilting = false
                touched = true
                stop()
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) pair(e)
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 2) twoFingers(e)
            MotionEvent.ACTION_POINTER_UP -> if (e.pointerCount == 2) {
                // Two fingers tapped at once.
                val still = (0..1).all { hypot(e.getX(it) - start[2 * it], e.getY(it) - start[2 * it + 1]) < slop }
                if (still && !scaled && !twisting && !tilting && e.eventTime - e.downTime < TAP) {
                    tapZoom(ceil(zoom - 1.01), (e.getX(0) + e.getX(1)) / 2, level(e))
                }
            }
        }
        if (!tilting) scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            touched = false
            // Nearly north becomes north.
            if (twisting && bearing != 0.0 && abs(bearing) < SNAP) animateTurn(0.0, pitch)
            rest()
            plan()
        }
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        super.onSizeChanged(w, h, oldW, oldH)
        camera = look(x, y, zoom)
        plan()
        show()
    }

    // --- Deciding what to paint ---

    // Calls visit for each square of a grid that the view, grown by margin pixels, touches.
    // size: of a square, in the camera's map pixels.
    private inline fun squares(c: MapCamera, size: Double, margin: Double, visit: (Int, Int) -> Unit) {
        val last = (c.world / size - 1e-6).toInt()
        for (j in floor((c.centerY + c.top - margin) / size).toInt().coerceAtLeast(0)..floor((c.centerY + c.bottom + margin) / size).toInt().coerceAtMost(last))
            for (i in floor((c.centerX + c.left - margin) / size).toInt().coerceAtLeast(0)..floor((c.centerX + c.right + margin) / size).toInt().coerceAtMost(last)) {
                val x0 = i * size - c.centerX
                val y0 = j * size - c.centerY
                if (c.sees(x0, y0, x0 + size, y0 + size, margin)) visit(i, j)
            }
    }

    // The pieces of a sheet that the view needs, those at the center first.
    private fun cover(c: MapCamera, sheet: Sheet, margin: Double): List<PieceKey> {
        val size = PIECE * (c.world / sheet.world)
        val far = HashSet<PieceKey>()
        val out = ArrayList<PieceKey>()
        squares(c, size, margin) { i, j ->
            val x0 = (i / 2) * 2 * size - c.centerX
            val y0 = (j / 2) * 2 * size - c.centerY
            // Beyond this, half the detail is as much as can be seen.
            if (c.nearest(x0, y0, x0 + 2 * size, y0 + 2 * size) < FAR) out += PieceKey(0, i, j)
            else PieceKey(1, i / 2, j / 2).let { if (far.add(it)) out += it }
        }
        return out.sortedBy { distance(c, sheet, it) }
    }

    private fun tilesSeen(c: MapCamera, z: Int, margin: Double): List<TileKey> {
        val out = ArrayList<TileKey>()
        squares(c, c.world / (1 shl z), margin) { i, j -> out += TileKey(z, i, j) }
        return out
    }

    // Starts whatever loading and painting the camera now needs. Cheap when there is nothing to do.
    private fun plan() {
        val from = origin ?: return
        val assets = assets ?: return
        if (destroyed || paused || width == 0 || height == 0) return
        val to = aim
        val c = to?.let { look(it[0], it[1], it[2]) } ?: camera
        val cz = c.zoom
        // While fingers are down the current pieces are stretched; the exact zoom is painted on release.
        val current = sheets.lastOrNull()
        val far = current == null || abs(current.zoom - cz) > if (touched) 0.6 else 1e-6
        val sheet = if (!far) current else Sheet(cz, worldSize(cz, density)).also {
            // The oldest sheet covered the view, so it stays; the ones between never did.
            while (sheets.size > 1) sheets.removeAt(sheets.size - 1)
            sheets += it
        }
        // The sheet's zoom, as in want(): mid-pinch it can lag the camera across a whole level.
        val z = tileZoom(sheet.zoom)
        val keys = tilesSeen(c, z, 2.0 * PIECE).toHashSet()
        val inView = cover(c, sheet, 0.0)
        val ring = cover(c, sheet, PIECE.toDouble())
        // A large piece can reach farther than that.
        for (key in inView + ring) keys += tilesOf(sheet, key)
        needed = keys
        val seen = tilesSeen(c, z, 0.0)
        // On the way elsewhere, what is passed still has to stand.
        val passed = if (to == null) emptyList() else tilesSeen(camera, tileZoom(camera.zoom), 0.0)
        // Used last, so that these are not what makes room for others.
        for (key in keys) tiles.get(key)
        for (key in passed) tiles.get(key)
        // A tile can take 15 MB with its buildings, so few are kept beyond those.
        val room = keys.size + passed.count { it !in keys } + SPARE_TILES
        if (tiles.maxSize() != room) tiles.resize(room)
        // All are asked for, whatever is missing.
        val covered = inView.count { want(from, assets, sheet, it) } == inView.size
        // Also where the ground is still there from before: buildings and names need the tile itself.
        for (key in seen) tile(from, assets, key)
        if (covered) {
            if (to == null) while (sheets.first() !== sheet) sheets.removeAt(0)
            // With the view done, one more ring makes the next pan seamless.
            ring.forEach { want(from, assets, sheet, it) }
        }
        if (to != null) return
        val extra = sheet.pieces.size - ring.size - SPARE_PIECES
        if (extra > 0) {
            val used = ring.toHashSet()
            // Of the rest, those in view fill in until the view is covered. The farthest go first.
            sheet.pieces.keys.filter { it !in used && (covered || !sees(c, sheet, it)) }
                .sortedByDescending { distance(c, sheet, it) }.take(extra).forEach { sheet.pieces -= it }
        }
        placeLabels(assets)
    }

    private fun sees(c: MapCamera, sheet: Sheet, k: PieceKey): Boolean {
        val s = PIECE * (c.world / sheet.world) * (1 shl k.level)
        return c.sees(k.i * s - c.centerX, k.j * s - c.centerY, (k.i + 1) * s - c.centerX, (k.j + 1) * s - c.centerY)
    }

    // From the center of the view to the middle of the piece.
    private fun distance(c: MapCamera, sheet: Sheet, k: PieceKey): Double {
        val s = PIECE * (c.world / sheet.world) * (1 shl k.level)
        return hypot((k.i + 0.5) * s - c.centerX, (k.j + 0.5) * s - c.centerY)
    }

    // The tiles a piece is painted from.
    private fun tilesOf(sheet: Sheet, key: PieceKey): List<TileKey> {
        val z = tileZoom(sheet.zoom)
        val per = (PIECE shl key.level) / sheet.world * (1 shl z)
        val last = (1 shl z) - 1
        fun along(i: Int) = (i * per).toInt()..((i + 1) * per - 1e-9).toInt().coerceAtMost(last)
        return along(key.j).flatMap { y -> along(key.i).map { x -> TileKey(z, x, y) } }
    }

    // Whether the piece is there; if not, gets it on its way.
    private fun want(from: Origin, assets: MapStyle, sheet: Sheet, key: PieceKey): Boolean {
        if (key in sheet.pieces) return true
        if (key in sheet.pending) return false
        val used = ArrayList<MapTile>()
        var ready = true
        for (at in tilesOf(sheet, key)) {
            val tile = tile(from, assets, at)
            if (tile == null) ready = false else used += tile
        }
        if (!ready) return false
        sheet.pending += key
        newest = sheet
        run(painters) {
            // Skipped if the view has moved on to another zoom by the time its turn comes.
            val bitmap = if (sheet !== newest) null else paint(assets, sheet, key, used)
            handler.post {
                sheet.pending -= key
                if (destroyed || paused || sheet !in sheets) return@post
                // Skipped by a pause that is over already, it may be needed again.
                if (bitmap == null) return@post plan()
                sheet.pieces[key] = Piece(bitmap)
                plan()
                show()
            }
        }
        return false
    }

    @Volatile private var newest: Sheet? = null

    private fun paint(assets: MapStyle, sheet: Sheet, key: PieceKey, tiles: List<MapTile>): Bitmap {
        val bitmap = Bitmap.createBitmap(PIECE, PIECE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val size = PIECE shl key.level
        canvas.scale(1f / (1 shl key.level), 1f / (1 shl key.level))
        MapPainter(assets, density).draw(canvas, sheet.zoom, key.i * size.toDouble(), key.j * size.toDouble(), size, tiles)
        return bitmap
    }

    private fun tile(from: Origin, assets: MapStyle, key: TileKey): MapTile? {
        tiles.get(key)?.let { return it }
        if (key in loading) return null
        val now = SystemClock.uptimeMillis()
        if (now < (retryAt[key] ?: 0)) return null
        loading += key
        val started = epoch
        run(loaders) {
            // Asked for again by plan() if the view comes back to it.
            val wanted = key in needed
            var moved: String? = null
            val tile = if (!wanted) null else try {
                MapTiles.load(from.source, from.url, key, assets.layers)
            } catch (_: FileNotFoundException) {
                moved = MapTiles.tileUrl(context.applicationContext, from.source, gone = from.url)?.takeIf { it != from.url }
                null
            } catch (_: Exception) { null }
            handler.post {
                if (destroyed || started != epoch) return@post
                loading -= key
                // Read again on return.
                if (paused) return@post
                if (!wanted) {
                    if (key in needed) plan()
                    return@post
                }
                if (moved != null) {
                    // A new build of the tiles replaced the one in use.
                    origin = Origin(from.source, moved)
                    retryAt.clear()
                } else if (tile != null) {
                    // Buildings that no longer fit are left out, not the ground.
                    val held = tiles.snapshot().values.sumOf { it.buildings?.bytes?.toLong() ?: 0L }
                    val fits = held + (tile.buildings?.bytes ?: 0) <= MAX_BUILDINGS
                    tiles.put(key, if (fits) tile else MapTile(key, tile.build, tile.vector, tile.relief, null))
                    retryAt -= key
                    if (tile.buildings != null) show()
                } else {
                    retryAt[key] = SystemClock.uptimeMillis() + RETRY
                    handler.postDelayed(retryLater, RETRY)
                }
                plan()
            }
        }
        return null
    }

    // Labels cover half a view beyond each edge and are chosen again when the camera nears the end of that.
    private fun placeLabels(assets: MapStyle) {
        if (placing) return
        val c = camera
        val old = labelCamera
        val moved = old == null || max(abs(c.x - old.x) * c.world / width, abs(c.y - old.y) * c.world / height) > 0.3
        val changed = old == null || abs(c.zoom - old.zoom) > (if (touched) 0.1 else 1e-6) ||
            abs(Math.IEEEremainder(c.bearing - old.bearing, 360.0)) > (if (touched) 5.0 else 1e-6) ||
            abs(c.pitch - old.pitch) > (if (touched) 3.0 else 1e-6) || c.width != old.width || c.height != old.height
        val z = tileZoom(zoom)
        val here = ArrayList<MapTile>()
        var missing = false
        for (key in tilesSeen(c, z, 0.0)) {
            val tile = tiles.get(key)
            if (tile != null) here += tile else if (key !in retryAt) missing = true
        }
        // The old labels stand until all that is in view has loaded.
        if (missing || here.isEmpty() || (!moved && !changed && here.all { it.id in labelTiles })) return
        val now = SystemClock.uptimeMillis()
        if (now < labelTime + LABEL_PAUSE) {
            handler.removeCallbacks(labelLater)
            handler.postDelayed(labelLater, labelTime + LABEL_PAUSE - now)
            return
        }
        // Tiles around the view join in if they happen to be there.
        val all = tilesSeen(c, z, max(width, height) / 2.0).mapNotNull { tiles.get(it) }
        placing = true
        val started = epoch
        labelTime = now
        run(placer) {
            val chosen = LabelPlacer(assets, density).place(c, all)
            handler.post {
                placing = false
                if (destroyed) return@post
                if (started != epoch) {
                    plan()
                    return@post
                }
                labels = chosen
                labelCamera = c
                labelTiles = all.mapTo(HashSet()) { it.id }
                plan()
                show()
            }
        }
    }

    private fun run(pool: java.util.concurrent.ExecutorService, job: () -> Unit) {
        try { pool.execute(job) } catch (_: RejectedExecutionException) {}
    }

    // --- Drawing ---

    // Has what is there now drawn from the camera as it is now.
    private fun show() {
        val assets = assets ?: return
        if (destroyed || width == 0 || height == 0) return
        val c = camera
        val pieces = ArrayList<Pair<Piece, FloatArray>>()
        val kept = HashSet<Piece>()
        for (sheet in sheets) {
            kept += sheet.pieces.values
            // The finer level over the coarser.
            for (level in 1 downTo 0) {
                val s = (PIECE shl level) * (c.world / sheet.world)
                for ((key, piece) in sheet.pieces) {
                    if (key.level != level) continue
                    val x0 = key.i * s - c.centerX
                    val y0 = key.j * s - c.centerY
                    val x1 = (key.i + 1) * s - c.centerX
                    val y1 = (key.j + 1) * s - c.centerY
                    if (c.sees(x0, y0, x1, y1)) pieces += piece to floatArrayOf(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat())
                }
            }
        }
        // At any zoom: the GPU has the only copy, and forgets buildings that are not among these.
        val buildings = tiles.snapshot().values.filter { it.buildings != null }
        renderer.frame = MapFrame(c, assets, pieces, kept, buildings, labels, circles.mapNotNull { placed(it, c) })
        requestRender()
    }

    // Null when it is out of view.
    private fun placed(circle: MapCircle, c: MapCamera): FrameCircle? {
        if (circle.radius <= 0) return null
        val at = circle.center ?: return FrameCircle(circle, 0.0, 0.0, circle.radius * c.perMeter)
        val x = mercatorX(at.lon) * c.world - c.centerX
        val y = mercatorY(at.lat) * c.world - c.centerY
        val r = circle.radius * perMeter(c.world, at.lat)
        return if (c.sees(x - r, y - r, x + r, y + r, circle.strokeWidth.toDouble() * density)) FrameCircle(circle, x, y, r) else null
    }

    /**
     * Call when the screen goes out of sight. Frees the tiles and the ground around the view, but keeps the
     * picture in view for the return.
     */
    override fun onPause() {
        if (!paused && !destroyed) {
            paused = true
            // Loads and paintings still queued are skipped.
            needed = emptySet()
            newest = null
            tiles.evictAll()
            for (sheet in sheets) sheet.pieces.keys.retainAll { sees(camera, sheet, it) }
            show()
            // Runs before the pause takes the GL context away.
            queueEvent(renderer::trim)
        }
        super.onPause()
    }

    /** Call when the screen comes into sight. Reads the tiles again, from the HTTP cache if there is one (see [installCache]). */
    override fun onResume() {
        super.onResume()
        if (!paused) return
        paused = false
        plan()
        show()
    }

    /** Stops all work for good. The view cannot be used after. */
    public fun destroy() {
        destroyed = true
        arrival = null
        stop()
        turning?.cancel()
        handler.removeCallbacksAndMessages(null)
        listOf(loaders, painters, placer).forEach { it.shutdownNow() }
        sheets.clear()
        tiles.evictAll()
        labels = null
        renderer.frame = null
    }

    public companion object {
        public const val MIN_ZOOM: Double = 4.0
        public const val MAX_ZOOM: Double = 20.0
        public const val MAX_PITCH: Double = MapCamera.MAX_PITCH

        /**
         * Keeps tiles on the device, so that places seen before load quickly and offline. This sets the
         * [android.net.http.HttpResponseCache] of the whole app, so it is up to the app to call it, once and
         * before the first [load]. Does nothing if there is one already.
         */
        @JvmStatic
        @JvmOverloads
        public fun installCache(context: Context, bytes: Long = 64L * 1024 * 1024): Unit = MapTiles.installCache(context, bytes)

        // Pieces are squares this many pixels wide, 1 MB each.
        private const val PIECE = 512
        // Kept beyond the view and the ring around it, so that small moves back and forth cost nothing.
        private const val SPARE_PIECES = 8
        private const val SPARE_TILES = 4
        private const val RETRY = 4000L
        // Bytes of buildings held at once.
        private const val MAX_BUILDINGS = 256L * 1024 * 1024
        private const val LABEL_PAUSE = 250L
        // Times as far as the center, from where pieces are painted at half the detail.
        private const val FAR = 1.5
        // Degrees of tilt per dp, as in MapLibre.
        private const val TILT = 0.5
        // Degrees from north that count as north.
        private const val SNAP = 7.0
        private const val TAP = 300L
    }
}
