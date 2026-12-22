package io.github.hamtit.mapviewer

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

// A square of the ground as a picture, handed over to the GPU when it is first drawn.
internal class Piece(@Volatile var bitmap: Bitmap?)

// Everything one frame shows. Made on the UI thread and not changed after.
internal class MapFrame(
    val camera: MapCamera, val assets: MapStyle,
    // Drawn in this order, each at its left, top, right and bottom on the ground.
    val pieces: List<Pair<Piece, FloatArray>>,
    // All pieces that may be drawn again; the GPU forgets others.
    val kept: Set<Piece>,
    val buildings: List<MapTile>, val labels: LabelSet?,
    val circles: List<FrameCircle>,
)

// A circle with its middle and radius in map pixels from the center.
internal class FrameCircle(val circle: MapCircle, val x: Double, val y: Double, val radius: Double)

// Draws the map with OpenGL ES: the ground, the buildings, the circles and then the labels. Runs on the
// GL thread. The buildings follow MapLibre's fill-extrusion, light included.
internal class MapRenderer(
    private val density: Float, private val again: () -> Unit,
    // The map has come on screen.
    private val onShown: () -> Unit,
    // The GPU has lost all pieces.
    private val onLost: () -> Unit,
) : GLSurfaceView.Renderer {
    @Volatile var frame: MapFrame? = null

    private var ground = 0
    private var walls = 0
    private var flat = 0
    private var letters = 0
    private var sharpness = 0f
    private var used = false
    private var shown = false

    private class Mesh(val vertices: Int, val indices: Int)
    private val pieces = HashMap<Piece, Int>()
    private val meshes = HashMap<MapTile, Mesh>()
    private val sheets = HashMap<LabelSet, Int>()
    private var sprite = 0
    // What the texture was made from.
    private var spriteSheet: Bitmap? = null
    private var stream = 0
    private var quads = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // Whatever the last context held went with it.
        pieces.clear()
        meshes.clear()
        sheets.clear()
        sprite = 0
        if (used) onLost()
        used = true
        ground = program(GROUND_VERTEX, GROUND_FRAGMENT)
        walls = program(BUILDING_VERTEX, COLOR_FRAGMENT)
        flat = program(FLAT_VERTEX, FLAT_FRAGMENT)
        letters = program(LABEL_VERTEX, LABEL_FRAGMENT)
        val ids = IntArray(2)
        glGenBuffers(2, ids, 0)
        stream = ids[0]
        quads = ids[1]
        val order = ByteBuffer.allocateDirect(MAX_QUADS * 12).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (q in 0 until MAX_QUADS) for (i in intArrayOf(0, 1, 2, 1, 3, 2)) order.put((4 * q + i).toShort())
        order.flip()
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, quads)
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, MAX_QUADS * 12, order, GL_STATIC_DRAW)
        // Keeps the ground sharp where it is seen at a slant.
        sharpness = if ("GL_EXT_texture_filter_anisotropic" in glGetString(GL_EXTENSIONS).orEmpty()) 4f else 0f
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) = glViewport(0, 0, width, height)

    override fun onDrawFrame(gl: GL10?) {
        val f = frame
        // The style's own background, shown where nothing is painted yet.
        val back = f?.assets?.layers?.firstOrNull { it.type == "background" }
            ?.color("background-color", StyleScope(f.camera.zoom), MapStyle.BACKGROUND) ?: MapStyle.BACKGROUND
        glClearColor(Color.red(back) / 255f, Color.green(back) / 255f, Color.blue(back) / 255f, 1f)
        // Clearing obeys the masks the buildings leave behind.
        glDepthMask(true)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT or GL_STENCIL_BUFFER_BIT)
        if (f == null) return
        forget(f)
        val matrix = f.camera.matrix()
        ground(f, matrix)
        buildings(f, matrix)
        circles(f, matrix)
        labels(f, matrix)
        if (!shown && f.pieces.isNotEmpty()) {
            shown = true
            onShown()
        }
    }

    // Frees what the newest frame no longer needs without drawing it. On the GL thread.
    fun trim() {
        // Without a context nothing can be freed; the next frame does it then.
        if (EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT) frame?.let(::forget)
    }

    private fun forget(f: MapFrame) {
        pieces.entries.removeAll { (piece, id) -> (piece !in f.kept).also { if (it) glDeleteTextures(1, intArrayOf(id), 0) } }
        val tiles = f.buildings.toSet()
        meshes.entries.removeAll { (tile, m) -> (tile !in tiles).also { if (it) glDeleteBuffers(2, intArrayOf(m.vertices, m.indices), 0) } }
    }

    private fun texture(bitmap: Bitmap, mipmaps: Boolean): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glBindTexture(GL_TEXTURE_2D, id[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, if (mipmaps) GL_LINEAR_MIPMAP_LINEAR else GL_LINEAR)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        if (mipmaps) {
            glGenerateMipmap(GL_TEXTURE_2D)
            if (sharpness > 0) glTexParameterf(GL_TEXTURE_2D, MAX_ANISOTROPY, sharpness)
        }
        return id[0]
    }

    // --- Ground ---

    private fun ground(f: MapFrame, matrix: FloatArray) {
        glUseProgram(ground)
        glUniformMatrix4fv(glGetUniformLocation(ground, "matrix"), 1, false, matrix, 0)
        val box = glGetUniformLocation(ground, "box")
        for ((piece, at) in f.pieces) {
            val id = pieces[piece] ?: piece.bitmap?.let { bitmap ->
                texture(bitmap, true).also {
                    pieces[piece] = it
                    piece.bitmap = null
                    bitmap.recycle()
                }
            } ?: continue
            glBindTexture(GL_TEXTURE_2D, id)
            glUniform4fv(box, 1, at, 0)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    // --- Buildings ---

    private fun buildings(f: MapFrame, matrix: FloatArray) {
        val c = f.camera
        val layer = f.assets.layers.firstOrNull { it.type == "fill-extrusion" && it.visible(c.zoom) } ?: return
        if (f.buildings.isEmpty()) return
        val scope = StyleScope(c.zoom)
        val color = layer.color("fill-extrusion-color", scope, Color.BLACK)
        glUseProgram(walls)
        glUniformMatrix4fv(glGetUniformLocation(walls, "matrix"), 1, false, matrix, 0)
        glUniform4f(
            glGetUniformLocation(walls, "color"), Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f,
            layer.number("fill-extrusion-opacity", scope, 1.0).toFloat(),
        )
        // MapLibre's default light, from the lower left of the screen however the map is turned.
        glUniform3f(
            glGetUniformLocation(walls, "light"),
            c.groundX(LIGHT_X, LIGHT_Y).toFloat(), c.groundY(LIGHT_X, LIGHT_Y).toFloat(), LIGHT_Z.toFloat(),
        )
        val place = glGetUniformLocation(walls, "place")
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glEnableVertexAttribArray(2)
        // The runs of indices in view, as first and count, for each tile that has any. Only those tiles
        // are sent to the GPU.
        val seen = f.buildings.mapNotNull { tile ->
            val mesh = tile.buildings ?: return@mapNotNull null
            val size = c.world / (1 shl tile.key.z)
            val s = size / VectorTile.EXTENT
            val x = tile.key.x * size - c.centerX
            val y = tile.key.y * size - c.centerY
            val runs = ArrayList<IntArray>()
            for (cell in mesh.cells) {
                if (!c.seesTall(x + cell.minX * s, y + cell.minY * s, x + cell.maxX * s, y + cell.maxY * s, cell.top * c.perMeter)) continue
                // Squares that follow each other are drawn at once.
                val last = runs.lastOrNull()
                if (last != null && last[0] + last[1] == cell.first) last[1] += cell.count
                else runs += intArrayOf(cell.first, cell.count)
            }
            if (runs.isEmpty()) return@mapNotNull null
            val m = meshes[tile] ?: mesh.data?.let { data ->
                upload(data).also {
                    meshes[tile] = it
                    mesh.data = null
                }
            } ?: return@mapNotNull null
            Triple(m, floatArrayOf(x.toFloat(), y.toFloat(), s.toFloat(), c.perMeter.toFloat()), runs)
        }
        fun draw() {
            for ((m, at, runs) in seen) {
                glBindBuffer(GL_ARRAY_BUFFER, m.vertices)
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, m.indices)
                glVertexAttribPointer(0, 2, GL_SHORT, false, BuildingMesh.STRIDE, 0)
                glVertexAttribPointer(1, 1, GL_FLOAT, false, BuildingMesh.STRIDE, 4)
                glVertexAttribPointer(2, 3, GL_BYTE, true, BuildingMesh.STRIDE, 8)
                glUniform4fv(place, 1, at, 0)
                for ((first, count) in runs) glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_INT, first * 4)
            }
        }
        // First only how near each pixel is, then the nearest surface alone in see-through color, so
        // that the ground shows through but not one building through another.
        glEnable(GL_DEPTH_TEST)
        glDepthFunc(GL_LESS)
        glColorMask(false, false, false, false)
        draw()
        glColorMask(true, true, true, true)
        glDepthFunc(GL_LEQUAL)
        glDepthMask(false)
        glEnable(GL_BLEND)
        // Buildings on the edge of two tiles are in both, but each pixel is colored once.
        glEnable(GL_STENCIL_TEST)
        glStencilFunc(GL_EQUAL, 0, 0xFF)
        glStencilOp(GL_KEEP, GL_KEEP, GL_INCR)
        draw()
        glDisable(GL_STENCIL_TEST)
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_BLEND)
        glDisableVertexAttribArray(1)
        glDisableVertexAttribArray(2)
    }

    private fun upload(mesh: BuildingMesh.Data): Mesh {
        val ids = IntArray(2)
        glGenBuffers(2, ids, 0)
        glBindBuffer(GL_ARRAY_BUFFER, ids[0])
        glBufferData(GL_ARRAY_BUFFER, mesh.vertices.limit(), mesh.vertices, GL_STATIC_DRAW)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ids[1])
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, mesh.indices.limit() * 4, mesh.indices, GL_STATIC_DRAW)
        return Mesh(ids[0], ids[1])
    }

    // --- Circles ---

    private var numbers: FloatBuffer = floats(16 * 1024)
    private fun floats(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun send(data: FloatArray, size: Int) {
        if (numbers.capacity() < size) numbers = floats(size * 2)
        numbers.clear()
        numbers.put(data, 0, size).flip()
        glBindBuffer(GL_ARRAY_BUFFER, stream)
        glBufferData(GL_ARRAY_BUFFER, size * 4, numbers, GL_STREAM_DRAW)
    }

    // They lie on the ground but are drawn over the buildings, so that all of them can be seen.
    private fun circles(f: MapFrame, matrix: FloatArray) {
        for (c in f.circles) circle(c, matrix)
    }

    private fun circle(c: FrameCircle, matrix: FloatArray) {
        val edge = c.circle.strokeWidth / 2 * density
        // A strip from the center to the rim, then one along the rim.
        val points = FloatArray(8 * (CIRCLE + 1))
        for (ring in 0..1) for (i in 0..CIRCLE) {
            val a = 2 * PI * i / CIRCLE
            val inner = if (ring == 0) 0.0 else max(c.radius - edge, 0.0)
            val outer = if (ring == 0) c.radius else c.radius + edge
            val at = 4 * (ring * (CIRCLE + 1) + i)
            points[at] = (c.x + inner * cos(a)).toFloat()
            points[at + 1] = (c.y + inner * sin(a)).toFloat()
            points[at + 2] = (c.x + outer * cos(a)).toFloat()
            points[at + 3] = (c.y + outer * sin(a)).toFloat()
        }
        send(points, points.size)
        glUseProgram(flat)
        glUniformMatrix4fv(glGetUniformLocation(flat, "matrix"), 1, false, matrix, 0)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glEnable(GL_BLEND)
        val color = glGetUniformLocation(flat, "color")
        // Premultiplied.
        fun set(argb: Int) {
            val a = Color.alpha(argb) / 255f
            glUniform4f(color, Color.red(argb) / 255f * a, Color.green(argb) / 255f * a, Color.blue(argb) / 255f * a, a)
        }
        set(c.circle.fillColor)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 2 * (CIRCLE + 1))
        set(c.circle.strokeColor)
        glDrawArrays(GL_TRIANGLE_STRIP, 2 * (CIRCLE + 1), 2 * (CIRCLE + 1))
        glDisable(GL_BLEND)
    }

    // --- Labels ---

    // A label fading in, or out once it is no longer among those chosen.
    private class Shown(val label: MapLabel, val set: LabelSet, var alpha: Float, var leaving: Boolean = false)
    private var current: LabelSet? = null
    private var labels = emptyList<Shown>()
    private var lastTime = 0L

    private fun choose(next: LabelSet?, world: Double) {
        if (next === current) return
        current = next
        val before = labels.groupByTo(HashMap()) { it.label.name }
        val fresh = next?.labels.orEmpty().map { l ->
            // One that was there already carries on as it is.
            val old = before[l.name]?.let { same ->
                same.firstOrNull { hypot(it.label.x - l.x, it.label.y - l.y) * world < 24 * density }?.also { same -= it }
            }
            Shown(l, next!!, old?.alpha ?: 0f)
        }
        val leaving = before.values.flatten().filter { it.alpha > 0 }.onEach { it.leaving = true }
        labels = leaving + fresh
    }

    private fun labels(f: MapFrame, matrix: FloatArray) {
        if (spriteSheet !== f.assets.sprite) {
            // Another style: the icons of labels on their way out are not on its sheet.
            if (sprite != 0) glDeleteTextures(1, intArrayOf(sprite), 0)
            sprite = 0
            spriteSheet = f.assets.sprite
            current = null
            labels = emptyList()
        }
        choose(f.labels, f.camera.world)
        val now = SystemClock.uptimeMillis()
        // After a pause the first frame counts as one step, not as all the time since.
        val step = (now - lastTime).coerceIn(0, 32) / FADE
        lastTime = now
        var fading = false
        for (l in labels) {
            l.alpha = (l.alpha + if (l.leaving) -step else step).coerceIn(0f, 1f)
            if (if (l.leaving) l.alpha > 0 else l.alpha < 1) fading = true
        }
        labels = labels.filter { !it.leaving || it.alpha > 0 }
        val inUse = labels.mapTo(HashSet()) { it.set }
        sheets.entries.removeAll { (set, id) -> (set !in inUse).also { if (it) glDeleteTextures(1, intArrayOf(id), 0) } }

        glUseProgram(letters)
        glEnable(GL_BLEND)
        for (i in 0..2) glEnableVertexAttribArray(i)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, quads)
        val picture = glGetUniformLocation(letters, "picture")
        // Icons first, then for each sheet the halos, and the letters over all of them.
        glUniform1f(picture, 1f)
        if (labels.any { it.label.icons.isNotEmpty() }) {
            // Bound first: a full batch is drawn at once.
            if (sprite == 0) sprite = texture(f.assets.sprite, false)
            glBindTexture(GL_TEXTURE_2D, sprite)
            for (l in labels) add(f.camera, matrix, l, l.label.icons, Color.WHITE)
            flush()
        }
        glUniform1f(picture, 0f)
        for (set in inUse) {
            val sheet = set.sheet ?: continue
            glBindTexture(GL_TEXTURE_2D, sheets.getOrPut(set) { texture(sheet, false) })
            for (l in labels) if (l.set === set) add(f.camera, matrix, l, l.label.halos, l.label.haloColor)
            for (l in labels) if (l.set === set) add(f.camera, matrix, l, l.label.fills, l.label.fillColor)
            flush()
        }
        for (i in 0..2) glDisableVertexAttribArray(i)
        glDisable(GL_BLEND)
        if (fading) again()
    }

    private var data = FloatArray(16 * 1024)
    private var floats = 0

    // Queues a label's pictures at their place on the screen, unless out of view.
    private fun add(c: MapCamera, m: FloatArray, l: Shown, q: FloatArray, color: Int) {
        if (q.isEmpty()) return
        val gx = l.label.x * c.world - c.centerX
        val gy = l.label.y * c.world - c.centerY
        val ty = c.turnedY(gx, gy)
        val depth = c.depth(ty)
        if (depth < c.distance * 0.1) return
        var sx = c.screenX(c.turnedX(gx, gy), ty)
        var sy = c.screenY(ty)
        val reach = 150 * density
        if (sx < -reach || sy < -reach || sx > c.width + reach || sy > c.height + reach) return
        if (c.flat) {
            sx = Math.round(sx).toDouble()
            sy = Math.round(sy).toDouble()
        }
        val lying = l.label.lying
        val k = uprightScale(depth / c.distance)
        // On the ground from the anchor, or from where rounding put it.
        val ox = if (c.flat) sx - c.width / 2.0 else gx
        val oy = if (c.flat) sy - c.height / 2.0 else gy
        if (data.size < floats + 3 * q.size) data = data.copyOf(2 * data.size + 3 * q.size)
        for (i in q.indices step 12) {
            if (floats / VERTEX >= 4 * MAX_QUADS) flush()
            for (corner in 0 until 4) {
                val dx = q[i + 2 * corner]
                val dy = q[i + 2 * corner + 1]
                if (lying) {
                    val x = (ox + dx).toFloat()
                    val y = (oy + dy).toFloat()
                    data[floats++] = m[0] * x + m[4] * y + m[12]
                    data[floats++] = m[1] * x + m[5] * y + m[13]
                    data[floats++] = m[3] * x + m[7] * y + m[15]
                } else {
                    data[floats++] = ((sx + dx * k) / c.width * 2 - 1).toFloat()
                    data[floats++] = (1 - (sy + dy * k) / c.height * 2).toFloat()
                    data[floats++] = 1f
                }
                data[floats++] = q[i + if (corner % 2 == 0) 8 else 10]
                data[floats++] = q[i + if (corner < 2) 9 else 11]
                data[floats++] = Color.red(color) / 255f * l.alpha
                data[floats++] = Color.green(color) / 255f * l.alpha
                data[floats++] = Color.blue(color) / 255f * l.alpha
                data[floats++] = l.alpha
            }
        }
    }

    private fun flush() {
        if (floats == 0) return
        send(data, floats)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, VERTEX * 4, 0)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, VERTEX * 4, 12)
        glVertexAttribPointer(2, 4, GL_FLOAT, false, VERTEX * 4, 20)
        glDrawElements(GL_TRIANGLES, floats / VERTEX / 4 * 6, GL_UNSIGNED_SHORT, 0)
        floats = 0
    }

    // Smooth edges where the GPU offers them, and always the depth and stencil that buildings need.
    object Config : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            for (samples in intArrayOf(4, 0)) for (depth in intArrayOf(24, 16)) {
                val wanted = intArrayOf(
                    EGL10.EGL_RENDERABLE_TYPE, 0x40, // OpenGL ES 3
                    EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, depth, EGL10.EGL_STENCIL_SIZE, 8,
                    EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL10.EGL_SAMPLES, samples,
                    EGL10.EGL_NONE,
                )
                val found = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                if (egl.eglChooseConfig(display, wanted, found, 1, count) && count[0] > 0) return found[0]!!
            }
            throw IllegalStateException("no OpenGL ES 3 surface")
        }
    }

    private companion object {
        const val MAX_ANISOTROPY = 0x84FE
        const val MAX_QUADS = 16 * 1024
        // Numbers per label vertex: x, y, w, picture x, y, and premultiplied color.
        const val VERTEX = 9
        const val CIRCLE = 128
        // Milliseconds for a label to appear, as in MapLibre.
        const val FADE = 300f
        // Distance 1.15, 210 degrees clockwise from the top of the screen, 30 degrees from overhead.
        const val LIGHT_X = -0.2875
        const val LIGHT_Y = 0.498
        const val LIGHT_Z = 0.996

        const val GROUND_VERTEX = """#version 300 es
            uniform mat4 matrix;
            uniform vec4 box;
            out highp vec2 at;
            void main() {
                at = vec2(gl_VertexID & 1, gl_VertexID >> 1);
                // Picked, not blended, so that neighbours share their edge exactly.
                gl_Position = matrix * vec4(at.x > 0.5 ? box.z : box.x, at.y > 0.5 ? box.w : box.y, 0.0, 1.0);
            }"""
        const val GROUND_FRAGMENT = """#version 300 es
            precision mediump float;
            uniform sampler2D picture;
            in highp vec2 at;
            out vec4 result;
            void main() { result = vec4(texture(picture, at).rgb, 1.0); }"""

        // From MapLibre's fill_extrusion.vertex.glsl, for its default white light of intensity 0.5.
        const val BUILDING_VERTEX = """#version 300 es
            uniform mat4 matrix;
            uniform vec4 place;
            uniform vec4 color;
            uniform vec3 light;
            layout(location = 0) in vec2 spot;
            layout(location = 1) in float height;
            layout(location = 2) in vec3 side;
            out vec4 shade;
            void main() {
                gl_Position = matrix * vec4(spot * place.z + place.xy, height * place.w, 1.0);
                float brightness = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
                bool roof = side.xy == vec2(0.0);
                float lit = clamp(dot(roof ? vec3(0.0, 0.0, 1.0) : vec3(side.xy, 0.0), light), 0.0, 1.0);
                lit = mix(0.5, max(1.5 - brightness, 1.0), lit) * side.z;
                shade = vec4(clamp((color.rgb + 0.03) * lit, 0.0, 1.0), 1.0) * color.a;
            }"""
        const val COLOR_FRAGMENT = """#version 300 es
            precision mediump float;
            in vec4 shade;
            out vec4 result;
            void main() { result = shade; }"""

        const val FLAT_VERTEX = """#version 300 es
            uniform mat4 matrix;
            layout(location = 0) in vec2 spot;
            void main() { gl_Position = matrix * vec4(spot, 0.0, 1.0); }"""
        const val FLAT_FRAGMENT = """#version 300 es
            precision mediump float;
            uniform vec4 color;
            out vec4 result;
            void main() { result = color; }"""

        const val LABEL_VERTEX = """#version 300 es
            layout(location = 0) in vec3 spot;
            layout(location = 1) in vec2 corner;
            layout(location = 2) in vec4 color;
            out highp vec2 at;
            out vec4 tint;
            void main() {
                gl_Position = vec4(spot.xy, 0.0, spot.z);
                at = corner;
                tint = color;
            }"""
        const val LABEL_FRAGMENT = """#version 300 es
            precision mediump float;
            uniform sampler2D sheet;
            uniform float picture;
            in highp vec2 at;
            in vec4 tint;
            out vec4 result;
            void main() {
                vec4 c = texture(sheet, at);
                result = picture > 0.5 ? c * tint.a : tint * c.a;
            }"""

        fun program(vertex: String, fragment: String): Int {
            val program = glCreateProgram()
            for ((type, source) in listOf(GL_VERTEX_SHADER to vertex, GL_FRAGMENT_SHADER to fragment)) {
                val shader = glCreateShader(type)
                glShaderSource(shader, source)
                glCompileShader(shader)
                glAttachShader(program, shader)
                glDeleteShader(shader)
            }
            glLinkProgram(program)
            val ok = IntArray(1)
            glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
            // Not worth a crash: a context lost just now fails here too, and a new one follows.
            if (ok[0] == 0) Log.e("MobileMapViewer", "map shader: ${glGetProgramInfoLog(program)}")
            return program
        }
    }
}
