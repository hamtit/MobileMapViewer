package io.github.hamtit.mapviewer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.icu.text.BreakIterator
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sin

// A piece of text, placed relative to its label's anchor. x, y is the baseline's start.
internal class Glyphs(val text: String, val x: Float, val y: Float, val angle: Float)

internal class LabelPaint(val fill: Paint, val halo: Paint?)

// An icon and text at a fixed spot on the map (0..1 across the world), as pictures to be drawn there.
// Each is 12 numbers: the corners top left, top right, bottom left, bottom right as x, y from the anchor
// in pixels, then the left, top, right and bottom of its picture as 0..1 of the sheet it is on.
internal class MapLabel(
    val x: Double, val y: Double,
    // Tells whether two placements chose the same label.
    val name: String,
    // Lies on the ground, with corners in ground directions; otherwise it faces the viewer.
    val lying: Boolean,
    val icons: FloatArray, val halos: FloatArray, val fills: FloatArray, val haloColor: Int, val fillColor: Int,
)

// The labels chosen for one camera and the sheet that holds their letters, as alpha only.
internal class LabelSet(val labels: List<MapLabel>, val sheet: Bitmap?)

// Labels keep more of their size with distance than the ground does, as in MapLibre.
// ratio: how many times farther away than the map's center.
internal fun uprightScale(ratio: Double) = 0.5 + 0.5 / ratio
internal fun lyingScale(ratio: Double) = 0.5 + 0.5 * ratio

// Chooses the labels for one camera, top layers first, leaving out those that would overlap.
internal class LabelPlacer(private val assets: MapStyle, private val density: Float) {
    // Covers the screen and half as much again beyond each edge.
    fun place(camera: MapCamera, tiles: List<MapTile>): LabelSet {
        val run = Run(camera)
        val placed = assets.layers.indices.reversed().filter { assets.layers[it].type == "symbol" && assets.layers[it].visible(camera.zoom) }
            .map { i -> ArrayList<Placed>().also { out -> tiles.forEach { t -> run.layer(assets.layers[i], t.vector.layers[i], t.key, out) } } }
        // Drawn in the style's order.
        return finish(camera, placed.asReversed().flatten())
    }

    private class Placed(
        val x: Double, val y: Double, val name: String, val lying: Boolean, val scale: Float,
        val icon: Rect?, val iconBox: RectF?, val iconAngle: Float, val paint: LabelPaint, val glyphs: List<Glyphs>,
    )

    // A text's picture on the sheet. left, top: from the start of its baseline.
    private class Cell(val left: Int, val top: Int, val width: Int, val height: Int) {
        var x = 0
        var y = 0
    }

    private fun finish(camera: MapCamera, placed: List<Placed>): LabelSet {
        // Letters recur, so each is on the sheet once per look.
        val cells = LinkedHashMap<Pair<String, Paint>, Cell>()
        val bounds = Rect()
        var x = 0
        var y = 0
        var row = 0
        fun cell(text: String, label: LabelPaint, p: Paint) {
            if (text to p !in cells) {
                label.fill.getTextBounds(text, 0, text.length, bounds)
                val pad = 2 + ceil((label.halo?.strokeWidth ?: 0f) / 2).toInt()
                val c = Cell(bounds.left - pad, bounds.top - pad, (bounds.width() + 2 * pad).coerceAtMost(SHEET), bounds.height() + 2 * pad)
                if (x + c.width > SHEET) { x = 0; y += row; row = 0 }
                c.x = x
                c.y = y
                x += c.width
                row = max(row, c.height)
                cells[text to p] = c
            }
        }
        for (l in placed) for (g in l.glyphs) {
            l.paint.halo?.let { cell(g.text, l.paint, it) }
            cell(g.text, l.paint, l.paint.fill)
        }
        // What does not fit goes without; no real map comes near.
        val height = (y + row).coerceAtMost(MAX_SHEET)
        val sheet = if (height == 0) null else Bitmap.createBitmap(SHEET, height, Bitmap.Config.ALPHA_8)
        if (sheet != null) {
            val canvas = Canvas(sheet)
            for ((key, c) in cells) canvas.drawText(key.first, (c.x - c.left).toFloat(), (c.y - c.top).toFloat(), key.second)
        }

        fun quads(l: Placed, p: Paint?): FloatArray {
            if (p == null) return FloatArray(0)
            val out = FloatArray(12 * l.glyphs.size)
            l.glyphs.forEachIndexed { i, g ->
                val c = cells.getValue(g.text to p)
                if (c.y + c.height > height) return@forEachIndexed
                quad(camera, l, out, 12 * i, g.x, g.y, g.angle, c.left * l.scale, c.top * l.scale, (c.left + c.width) * l.scale, (c.top + c.height) * l.scale)
                out[12 * i + 8] = c.x / SHEET.toFloat()
                out[12 * i + 9] = c.y / height.toFloat()
                out[12 * i + 10] = (c.x + c.width) / SHEET.toFloat()
                out[12 * i + 11] = (c.y + c.height) / height.toFloat()
            }
            return out
        }
        return LabelSet(placed.map { l ->
            val icons = if (l.icon == null || l.iconBox == null) FloatArray(0) else FloatArray(12).also { q ->
                quad(camera, l, q, 0, 0f, 0f, l.iconAngle, l.iconBox.left * l.scale, l.iconBox.top * l.scale, l.iconBox.right * l.scale, l.iconBox.bottom * l.scale)
                q[8] = l.icon.left / assets.sprite.width.toFloat()
                q[9] = l.icon.top / assets.sprite.height.toFloat()
                q[10] = l.icon.right / assets.sprite.width.toFloat()
                q[11] = l.icon.bottom / assets.sprite.height.toFloat()
            }
            MapLabel(l.x, l.y, l.name, l.lying, icons, quads(l, l.paint.halo), quads(l, l.paint.fill), l.paint.halo?.color ?: 0, l.paint.fill.color)
        }, sheet)
    }

    // Writes the corners of a box that is turned by angle degrees about x, y.
    private fun quad(
        camera: MapCamera, l: Placed, out: FloatArray, at: Int, x: Float, y: Float, angle: Float,
        left: Float, top: Float, right: Float, bottom: Float,
    ) {
        val cos = cos(Math.toRadians(angle.toDouble()))
        val sin = sin(Math.toRadians(angle.toDouble()))
        for (i in 0 until 4) {
            val bx = if (i % 2 == 0) left else right
            val by = if (i < 2) top else bottom
            val tx = x + bx * cos - by * sin
            val ty = y + bx * sin + by * cos
            out[at + 2 * i] = (if (l.lying) camera.groundX(tx, ty) else tx).toFloat()
            out[at + 2 * i + 1] = (if (l.lying) camera.groundY(tx, ty) else ty).toFloat()
        }
    }

    // Lines are followed in turned pixels (see MapCamera), so that text reads along the screen; overlaps
    // are looked for on the screen.
    private inner class Run(private val camera: MapCamera) {
        private val zoom = camera.zoom
        private val world = camera.world
        private val taken = HashMap<Long, ArrayList<RectF>>()
        private var paints: Pair<StyleLayer, LabelPaint>? = null

        fun layer(layer: StyleLayer, features: List<TileFeature>, key: TileKey, out: ArrayList<Placed>) {
            if (features.isEmpty()) return
            val tileSize = world / (1 shl key.z)
            val scale = tileSize / VectorTile.EXTENT
            val x0 = key.x * tileSize - camera.centerX
            val y0 = key.y * tileSize - camera.centerY
            val along = layer.text("symbol-placement", StyleScope(zoom)) == "line"
            // Names already set along lines here, to keep repeats apart.
            val repeats = HashMap<String, ArrayList<FloatArray>>()
            val margin = max(camera.width, camera.height) / 2.0
            for (f in features) {
                if (!camera.sees(x0 + f.minX * scale, y0 + f.minY * scale, x0 + f.maxX * scale, y0 + f.maxY * scale, margin)) continue
                val scope = StyleScope(zoom, f.type, f.props)
                val icon = assets.icon(layer.text("icon-image", scope))
                var text = layer.text("text-field", scope).trim()
                // No real name comes near; measuring a broken one could use up the memory.
                if (text.length > MAX_TEXT) text = ""
                if (text.isEmpty() && icon == null) continue
                if (layer.text("text-transform", scope) == "uppercase") text = text.uppercase(Locale.ROOT)
                if (along) {
                    var start = 0
                    for (end in f.ends) {
                        val line = FloatArray(end - start)
                        for (i in line.indices step 2) {
                            val gx = x0 + f.points[start + i] * scale
                            val gy = y0 + f.points[start + i + 1] * scale
                            line[i] = camera.turnedX(gx, gy).toFloat()
                            line[i + 1] = camera.turnedY(gx, gy).toFloat()
                        }
                        start = end
                        line(layer, scope, text, icon, line, x0, y0, tileSize, repeats, out)
                    }
                } else {
                    var start = 0
                    for (end in f.ends) {
                        val x = f.points[start]
                        val y = f.points[start + 1]
                        // Tiles repeat what lies just outside them; the neighbour labels those.
                        if (x in 0 until VectorTile.EXTENT && y in 0 until VectorTile.EXTENT) {
                            val gx = x0 + x * scale
                            val gy = y0 + y * scale
                            point(layer, scope, text, icon, camera.turnedX(gx, gy), camera.turnedY(gx, gy), out)
                        }
                        // Every point of a multipoint, but only the first of a line.
                        start = if (f.type == 1 && start + 2 < end) start + 2 else end
                    }
                }
            }
        }

        // Whether a turned point is on the screen or near enough to it to be labelled.
        private fun near(tx: Double, ty: Double): Boolean {
            if (camera.depth(ty) !in camera.distance * 0.1..camera.distance * 5) return false
            return camera.screenX(tx, ty) / camera.width in -0.5..1.5 && camera.screenY(ty) / camera.height in -0.5..1.5
        }

        private fun placed(
            layer: StyleLayer, tx: Double, ty: Double, text: String, lying: Boolean, scale: Float,
            icon: Rect?, iconBox: RectF?, angle: Float, paint: LabelPaint, glyphs: List<Glyphs>,
        ) = Placed(
            (camera.centerX + camera.groundX(tx, ty)) / world, (camera.centerY + camera.groundY(tx, ty)) / world,
            "${layer.id} $text", lying, scale, icon, iconBox, angle, paint, glyphs,
        )

        private fun point(layer: StyleLayer, scope: StyleScope, text: String, icon: Rect?, tx: Double, ty: Double, out: ArrayList<Placed>) {
            if (!near(tx, ty)) return
            val x = camera.screenX(tx, ty).toFloat()
            val y = camera.screenY(ty).toFloat()
            val k = uprightScale(camera.depth(ty) / camera.distance).toFloat()
            fun shown(b: RectF) = RectF(b.left * k, b.top * k, b.right * k, b.bottom * k)
            val iconBox = icon?.let { iconBox(it, layer, scope) }
            val iconSpot = iconBox?.let(::shown)
            // Checked before the text is measured, since most candidates end here.
            if (iconSpot != null && !layer.flag("icon-allow-overlap") && !free(iconSpot, x, y)) return
            val paint = paint(layer, scope)
            val p = paint.fill
            val size = p.textSize
            var glyphs = emptyList<Glyphs>()
            var textBox: RectF? = null
            if (text.isNotEmpty()) {
                val lines = wrap(text, (layer.number("text-max-width", scope, 10.0) * size).toFloat(), p)
                val widths = lines.map { p.measureText(it) }
                val w = widths.max()
                val h = lines.size * size * LINE_HEIGHT
                val (dx, dy) = layer.numbers("text-offset") ?: listOf(0.0, 0.0)
                val cx = (dx * size).toFloat()
                val cy = (dy * size).toFloat()
                val l = if (layer.text("text-anchor", scope) == "left") cx else cx - w / 2
                val t = when (layer.text("text-anchor", scope)) { "top" -> cy; "bottom" -> cy - h; else -> cy - h / 2 }
                glyphs = lines.mapIndexed { i, s ->
                    // On whole pixels, where letters are sharpest.
                    Glyphs(s, round(l + (w - widths[i]) / 2), round(t + (i + 0.5f) * size * LINE_HEIGHT + middle(p)), 0f)
                }
                textBox = shown(RectF(l, t, l + w, t + h))
                if (!free(textBox, x, y)) {
                    if (iconBox == null || !layer.flag("text-optional")) return
                    glyphs = emptyList()
                    textBox = null
                }
            }
            if (iconSpot != null) take(iconSpot, x, y)
            if (textBox != null) take(textBox, x, y)
            out += placed(layer, tx, ty, text, false, 1f, icon, iconBox, 0f, paint, glyphs)
        }

        private fun line(
            layer: StyleLayer, scope: StyleScope, text: String, icon: Rect?, line: FloatArray, x0: Double, y0: Double, tileSize: Double,
            repeats: HashMap<String, ArrayList<FloatArray>>, out: ArrayList<Placed>,
        ) {
            if (line.size < 4) return
            val walk = Walk(line)
            // Shields stay upright: they sit on the line but do not run along it.
            val upright = layer.text("text-rotation-alignment", scope) == "viewport"
            val paint = paint(layer, scope)
            val iconBox = icon?.let { iconBox(it, layer, scope) }
            val chars = if (text.isEmpty() || upright) emptyList() else clusters(text)
            val widths = FloatArray(chars.size) { paint.fill.measureText(chars[it]) }
            val length = when {
                chars.isNotEmpty() -> widths.sum()
                text.isNotEmpty() -> paint.fill.measureText(text)
                else -> iconBox?.width() ?: 0f
            }
            // Anchors are spaced as at the whole zoom level, so they hold still while it changes.
            val stretch = (world / worldSize(floor(zoom), density)).toFloat()
            var spacing = layer.number("symbol-spacing", scope, 250.0).toFloat() * density
            if (spacing - length < spacing / 4) spacing = length + spacing / 4
            spacing *= stretch
            val edge = { x: Float, y: Float ->
                // Turning back and forth loses a little, and lines often end exactly on the edge.
                val gx = camera.groundX(x.toDouble(), y.toDouble())
                val gy = camera.groundY(x.toDouble(), y.toDouble())
                gx <= x0 + EDGE || gy <= y0 + EDGE || gx >= x0 + tileSize - EDGE || gy >= y0 + tileSize - EDGE
            }
            val continued = edge(line[0], line[1])
            var at = if (continued) spacing / 2 else (length / 2 + 2 * paint.fill.textSize) * stretch % spacing
            if (at > walk.length && !continued) at = walk.length / 2
            while (at <= walk.length) {
                val here = at
                at += spacing
                // On an absurdly long line the step can be lost to rounding.
                if (at <= here) break
                if (here < length / 2 || here + length / 2 > walk.length) continue
                walk.seek(here)
                val x = walk.x
                val y = walk.y
                val tx = x.toDouble()
                val ty = y.toDouble()
                if (!near(tx, ty) || edge(x, y)) continue
                if (text.isNotEmpty() && repeats[text].orEmpty().any { hypot(it[0] - x, it[1] - y) < spacing / 2 }) continue
                val before = out.size
                if (upright) point(layer, scope, text, icon, tx, ty, out)
                else if (chars.isEmpty()) {
                    val ratio = camera.depth(ty) / camera.distance
                    val k = (lyingScale(ratio) / ratio).toFloat()
                    val spot = iconBox?.let { RectF(it.left * k, it.top * k, it.right * k, it.bottom * k) }
                    val sx = camera.screenX(tx, ty).toFloat()
                    val sy = camera.screenY(ty).toFloat()
                    if (spot != null && free(spot, sx, sy)) {
                        take(spot, sx, sy)
                        val turn = layer.number("icon-rotate", scope, 0.0).toFloat()
                        out += placed(layer, tx, ty, text, true, lyingScale(ratio).toFloat(), icon, iconBox, walk.angle + turn, paint, emptyList())
                    }
                } else along(layer, text, walk, here, x, y, chars, widths, paint)?.let { out += it }
                if (out.size > before && text.isNotEmpty()) repeats.getOrPut(text) { ArrayList() } += floatArrayOf(x, y)
            }
        }

        // Sets a name letter by letter along the line. Null where it does not fit.
        private fun along(
            layer: StyleLayer, text: String, walk: Walk, at: Float, x: Float, y: Float,
            chars: List<String>, widths: FloatArray, paint: LabelPaint,
        ): Placed? {
            val ratio = camera.depth(y.toDouble()) / camera.distance
            val scale = lyingScale(ratio).toFloat()
            val p = paint.fill
            // Japanese on a steep street runs top to bottom with its letters upright and evenly spaced,
            // Latin ones among them included, as MapLibre sets it.
            val vertical = chars.any { wide(it) } && steep(walk, at, widths.sum() * scale)
            val steps = if (vertical) FloatArray(chars.size) { p.textSize } else widths
            val length = steps.sum() * scale
            val from = at - length / 2
            if (from < 0 || from + length > walk.length || walk.turn(from, from + length) > MAX_TURN) return null
            walk.seek(from)
            val sx = walk.x
            val sy = walk.y
            walk.seek(from + length)
            val dx = walk.x - sx
            val dy = walk.y - sy
            val backwards = if (vertical) dy < 0 else dx < 0
            val half = p.textSize / 2 * (scale / ratio).toFloat()
            val boxes = ArrayList<RectF>(chars.size)
            var done = 0f
            val glyphs = chars.mapIndexed { i, c ->
                val mid = done + steps[i] * scale / 2
                done += steps[i] * scale
                walk.seek(if (backwards) from + length - mid else from + mid)
                var angle = walk.angle + if (backwards) 180f else 0f
                if (vertical) angle -= 90f
                if (vertical && c in SIDEWAYS) angle += 90f
                val r = Math.toRadians(angle.toDouble())
                val cos = cos(r).toFloat()
                val sin = sin(r).toFloat()
                val gx = walk.x - x
                val gy = walk.y - y
                val sx = camera.screenX(walk.x.toDouble(), walk.y.toDouble()).toFloat()
                val sy = camera.screenY(walk.y.toDouble()).toFloat()
                val box = RectF(sx - half, sy - half, sx + half, sy + half)
                if (!free(box, 0f, 0f)) return null
                boxes += box
                // From the letter's middle back to where its baseline starts.
                val bx = -widths[i] * scale / 2
                val by = middle(p) * scale
                Glyphs(c, gx + bx * cos - by * sin, gy + bx * sin + by * cos, angle)
            }
            boxes.forEach { take(it, 0f, 0f) }
            return placed(layer, x.toDouble(), y.toDouble(), text, true, scale, null, null, 0f, paint, glyphs)
        }

        // Whether a stretch of a line goes more up or down the screen than across it.
        private fun steep(walk: Walk, middle: Float, length: Float): Boolean {
            walk.seek(max(middle - length / 2, 0f))
            val fromX = camera.screenX(walk.x.toDouble(), walk.y.toDouble())
            val fromY = camera.screenY(walk.y.toDouble())
            walk.seek(minOf(middle + length / 2, walk.length))
            val byX = camera.screenX(walk.x.toDouble(), walk.y.toDouble()) - fromX
            return abs(camera.screenY(walk.y.toDouble()) - fromY) > abs(byX)
        }

        private fun iconBox(icon: Rect, layer: StyleLayer, scope: StyleScope): RectF {
            val s = (layer.number("icon-size", scope, 1.0) * density / MapStyle.SPRITE_SCALE / 2).toFloat()
            return RectF(-icon.width() * s, -icon.height() * s, icon.width() * s, icon.height() * s)
        }

        // Shared by a layer's labels and not changed once made, since they are drawn on another thread.
        private fun paint(layer: StyleLayer, scope: StyleScope): LabelPaint {
            paints?.takeIf { it.first === layer }?.let { return it.second }
            val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
            fill.textSize = (layer.number("text-size", scope, 16.0) * density).toFloat()
            fill.letterSpacing = layer.number("text-letter-spacing", scope, 0.0).toFloat()
            fill.color = layer.color("text-color", scope, Color.BLACK)
            fill.typeface = when {
                "Bold" in layer.font() -> Typeface.DEFAULT_BOLD
                "Italic" in layer.font() -> ITALIC
                else -> Typeface.DEFAULT
            }
            val width = layer.number("text-halo-width", scope, 0.0).toFloat() * density
            val color = layer.color("text-halo-color", scope, Color.TRANSPARENT)
            val halo = if (width <= 0 || color ushr 24 == 0) null else Paint(fill).apply {
                style = Paint.Style.STROKE
                strokeWidth = width * 2
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            return LabelPaint(fill, halo).also { paints = layer to it }
        }

        private inline fun cells(b: RectF, x: Float, y: Float, visit: (Long) -> Unit) {
            for (i in floor((b.left + x) / CELL).toInt()..floor((b.right + x) / CELL).toInt())
                for (j in floor((b.top + y) / CELL).toInt()..floor((b.bottom + y) / CELL).toInt())
                    visit((i.toLong() shl 32) or (j.toLong() and 0xFFFFFFFFL))
        }

        private fun free(b: RectF, x: Float, y: Float): Boolean {
            val pad = 2 * density
            cells(b, x, y) { c ->
                taken[c]?.forEach {
                    if (b.left + x - pad < it.right && b.right + x + pad > it.left && b.top + y - pad < it.bottom && b.bottom + y + pad > it.top) return false
                }
            }
            return true
        }

        private fun take(b: RectF, x: Float, y: Float) {
            val pad = 2 * density
            val r = RectF(b.left - pad, b.top - pad, b.right + pad, b.bottom + pad)
            val box = RectF(b.left + x, b.top + y, b.right + x, b.bottom + y)
            cells(r, x, y) { taken.getOrPut(it) { ArrayList() } += box }
        }
    }

    private companion object {
        const val LINE_HEIGHT = 1.2f
        const val MAX_TURN = 60f
        const val MAX_TEXT = 500
        const val CELL = 128f
        const val EDGE = 0.1
        // Turned along with vertical text.
        val SIDEWAYS = "ー〜～…‥―－-()（）「」『』【】[]〈〉《》".map { it.toString() }.toSet()
        const val SHEET = 2048
        const val MAX_SHEET = 4096
        val ITALIC: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)

        // From a line's middle down to its baseline.
        fun middle(p: Paint) = -(p.ascent() + p.descent()) / 2

        fun wide(s: String) = s.codePointAt(0) >= 0x2E80

        fun split(text: String, by: BreakIterator): List<String> {
            by.setText(text)
            val out = ArrayList<String>()
            var from = by.first()
            var to = by.next()
            while (to != BreakIterator.DONE) {
                out += text.substring(from, to)
                from = to
                to = by.next()
            }
            return out
        }

        fun clusters(text: String) = split(text, BreakIterator.getCharacterInstance(Locale.JAPANESE))

        // Lines of about the same length, none wider than max unless a single word is.
        fun wrap(text: String, max: Float, p: Paint): List<String> {
            val total = p.measureText(text)
            if (total <= max) return listOf(text)
            val aim = total / ceil(total / max)
            val out = ArrayList<String>()
            var line = ""
            for (part in split(text, BreakIterator.getLineInstance(Locale.JAPANESE))) {
                val w = p.measureText(line + part.trimEnd())
                if (line.isNotEmpty() && (w > max || w - aim > aim - p.measureText(line))) {
                    out += line.trim()
                    line = ""
                }
                line += part
            }
            if (line.isNotBlank()) out += line.trim()
            return out
        }
    }
}

// Finds points along a line of x, y pairs.
internal class Walk(private val line: FloatArray) {
    private val at = FloatArray(line.size / 2)
    val length: Float
    var x = 0f
        private set
    var y = 0f
        private set
    // Degrees, of the segment last found.
    var angle = 0f
        private set

    init {
        for (i in 1 until at.size) at[i] = at[i - 1] + hypot(line[2 * i] - line[2 * i - 2], line[2 * i + 1] - line[2 * i - 1])
        length = at.last()
    }

    private fun segment(d: Float): Int {
        val i = at.binarySearch(d)
        return (if (i >= 0) i else -i - 2).coerceIn(0, at.size - 2)
    }

    private fun angle(i: Int) =
        (atan2(line[2 * i + 3] - line[2 * i + 1], line[2 * i + 2] - line[2 * i]) * 180 / PI).toFloat()

    fun seek(d: Float) {
        val i = segment(d)
        val t = if (at[i + 1] > at[i]) (d - at[i]) / (at[i + 1] - at[i]) else 0f
        x = line[2 * i] + (line[2 * i + 2] - line[2 * i]) * t
        y = line[2 * i + 1] + (line[2 * i + 3] - line[2 * i + 1]) * t
        angle = angle(i)
    }

    // How much the line bends between two distances, in degrees.
    fun turn(from: Float, to: Float): Float {
        var sum = 0f
        for (i in segment(from) until segment(to)) {
            val d = abs(angle(i + 1) - angle(i))
            sum += if (d > 180) 360 - d else d
        }
        return max(sum, 0f)
    }
}
