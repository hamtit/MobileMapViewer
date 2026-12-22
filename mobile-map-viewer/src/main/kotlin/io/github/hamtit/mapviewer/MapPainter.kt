package io.github.hamtit.mapviewer

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

// Draws the ground, that is everything but standing buildings and labels, on the CPU into square pieces
// of the map that MapRenderer then sets in perspective.
internal class MapPainter(private val assets: MapStyle, private val density: Float) {
    // left, top: the piece's corner in map pixels at this zoom.
    fun draw(canvas: Canvas, zoom: Double, left: Double, top: Double, size: Int, tiles: List<MapTile>) {
        val scope = StyleScope(zoom)
        val world = worldSize(zoom, density)
        val paint = Paint()
        val path = Path()
        canvas.drawColor(MapStyle.BACKGROUND)
        assets.layers.forEachIndexed { index, layer ->
            if (!layer.visible(zoom) || layer.type == "symbol") return@forEachIndexed
            if (layer.type == "background") {
                canvas.drawColor(layer.color("background-color", scope, Color.WHITE))
                return@forEachIndexed
            }
            for (tile in tiles) {
                val tileSize = world / (1 shl tile.key.z)
                val x = tile.key.x * tileSize - left
                val y = tile.key.y * tileSize - top
                canvas.save()
                // Neighbours round their shared edge alike, so tiles meet without gaps or overlap.
                if (canvas.clipRect(x.roundToInt(), y.roundToInt(), (x + tileSize).roundToInt(), (y + tileSize).roundToInt())) {
                    paint.reset()
                    if (layer.type == "raster") tile.relief?.let {
                        paint.isFilterBitmap = true
                        paint.alpha = (layer.number("raster-opacity", scope, 1.0) * 255).roundToInt()
                        canvas.drawBitmap(it, null, RectF(x.toFloat(), y.toFloat(), (x + tileSize).toFloat(), (y + tileSize).toFloat()), paint)
                    } else {
                        val at = Placement(x, y, tileSize / VectorTile.EXTENT, size)
                        val features = tile.vector.layers[index]
                        if (layer.type == "fill") fill(canvas, layer, scope, features, at, paint, path, left, top)
                        else if (layer.type == "line") line(canvas, layer, scope, features, at, paint, path)
                    }
                }
                canvas.restore()
            }
        }
    }

    private class Placement(val x: Double, val y: Double, val scale: Double, val size: Int)

    private fun fill(
        canvas: Canvas, layer: StyleLayer, scope: StyleScope, features: List<TileFeature>, at: Placement,
        paint: Paint, path: Path, left: Double, top: Double,
    ) {
        if (!trace(features, at, 1.0, path)) return
        val opacity = layer.number("fill-opacity", scope, 1.0)
        paint.isAntiAlias = layer.text("fill-antialias", scope, "true") == "true"
        if (layer.has("fill-pattern")) {
            val r = assets.icon(layer.text("fill-pattern", scope)) ?: return
            val s = density / MapStyle.SPRITE_SCALE
            paint.shader = BitmapShader(
                Bitmap.createBitmap(assets.sprite, r.left, r.top, r.width(), r.height()),
                Shader.TileMode.REPEAT, Shader.TileMode.REPEAT,
            ).apply {
                // Counted from the map's corner, so the pattern runs on across pieces.
                setLocalMatrix(Matrix().apply {
                    setScale(s, s)
                    postTranslate(-(left % (r.width() * s)).toFloat(), -(top % (r.height() * s)).toFloat())
                })
            }
            paint.isFilterBitmap = true
            paint.alpha = (opacity * 255).roundToInt()
        } else paint.color = fade(layer.color("fill-color", scope, Color.BLACK), opacity)
        canvas.drawPath(path, paint)
        if (layer.has("fill-outline-color")) {
            paint.shader = null
            paint.style = Paint.Style.STROKE
            // A hairline: one pixel, and far cheaper than a stroke of that width.
            paint.strokeWidth = 0f
            paint.color = fade(layer.color("fill-outline-color", scope, Color.TRANSPARENT), opacity)
            canvas.drawPath(path, paint)
        }
    }

    private fun line(
        canvas: Canvas, layer: StyleLayer, scope: StyleScope, features: List<TileFeature>, at: Placement,
        paint: Paint, path: Path,
    ) {
        val width = (layer.number("line-width", scope, 1.0) * density).toFloat()
        val color = fade(layer.color("line-color", scope, Color.BLACK), layer.number("line-opacity", scope, 1.0))
        if (width <= 0 || color ushr 24 == 0 || !trace(features, at, width.toDouble(), path)) return
        paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = width
        paint.strokeCap = if (layer.text("line-cap", scope) == "round") Paint.Cap.ROUND else Paint.Cap.BUTT
        paint.strokeJoin = if (layer.text("line-join", scope) == "round") Paint.Join.ROUND else Paint.Join.MITER
        paint.strokeMiter = 2f
        layer.numbers("line-dasharray")?.takeIf { it[1] > 0 }?.let { (on, off) ->
            paint.pathEffect = DashPathEffect(floatArrayOf((on * width).toFloat(), (off * width).toFloat()), 0f)
        }
        canvas.drawPath(path, paint)
    }

    // Collects the features that reach this piece into one path. False when there are none.
    private fun trace(features: List<TileFeature>, at: Placement, margin: Double, path: Path): Boolean {
        path.rewind()
        val s = at.scale
        val minX = (-margin - at.x) / s
        val minY = (-margin - at.y) / s
        val maxX = (at.size + margin - at.x) / s
        val maxY = (at.size + margin - at.y) / s
        var any = false
        for (f in features) {
            if (f.maxX < minX || f.minX > maxX || f.maxY < minY || f.minY > maxY) continue
            any = true
            var i = 0
            for (end in f.ends) {
                var px = 0f
                var py = 0f
                val start = i
                while (i < end) {
                    val x = (at.x + f.points[i] * s).toFloat()
                    val y = (at.y + f.points[i + 1] * s).toFloat()
                    i += 2
                    if (i - 2 == start) path.moveTo(x, y)
                    // Points closer than half a pixel add work but nothing to see.
                    else if (i < end && max(abs(x - px), abs(y - py)) < 0.5f) continue
                    else path.lineTo(x, y)
                    px = x
                    py = y
                }
                if (f.type == 3) path.close()
            }
        }
        return any
    }

    private fun fade(color: Int, opacity: Double) =
        (color and 0xFFFFFF) or (((color ushr 24) * opacity).roundToInt() shl 24)
}
