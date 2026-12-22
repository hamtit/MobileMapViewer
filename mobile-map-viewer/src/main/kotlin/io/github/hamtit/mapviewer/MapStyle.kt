package io.github.hamtit.mapviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * How the map looks: the layers of a MapLibre style and the icons they use.
 *
 * Only the parts of the style language that the bundled style needs are supported; anything else throws
 * [IllegalArgumentException] here. The layers must be written for the OpenMapTiles schema. Text is drawn with
 * the device's own fonts, and there can be one `fill-extrusion` layer at most.
 *
 * @param json the style as JSON, of which only `layers` is read
 * @param sprite the sheet that holds all icons, at two pixels per dp
 * @param icons where each icon is on the sheet, by name
 */
public class MapStyle(json: String, internal val sprite: Bitmap, private val icons: Map<String, Rect>) {
    internal val layers = parseStyle(json)

    internal fun icon(name: String): Rect? = icons[name]

    public companion object {
        // The sprite sheet holds two pixels per dp.
        internal const val SPRITE_SCALE = 2f
        // Below everything, for styles whose own background does not cover it. The bundled style's.
        internal val BACKGROUND = 0xFFF8F4F0.toInt()
        private const val FOLDER = "mobile-map-viewer"
        private var last: Pair<String, MapStyle>? = null

        /**
         * The bundled style, OpenFreeMap's Liberty, with names in [language] (such as "ja" or "en") where the
         * map data has them and in the local language elsewhere. Blocks while it is read for the first time.
         */
        @Synchronized
        public fun bundled(context: Context, language: String): MapStyle {
            last?.let { if (it.first == language) return it.second }
            fun <T> open(name: String, read: (java.io.InputStream) -> T) = context.assets.open("$FOLDER/$name").use(read)
            val icons = JSONObject(open("sprite.json") { String(it.readBytes()) }).let { o ->
                o.keys().asSequence().associateWith { k ->
                    val a = o.getJSONArray(k)
                    Rect(a.getInt(0), a.getInt(1), a.getInt(0) + a.getInt(2), a.getInt(1) + a.getInt(3))
                }
            }
            val style = MapStyle(localized(open("style.json") { String(it.readBytes()) }, language), open("sprite.png") { BitmapFactory.decodeStream(it) }, icons)
            last = language to style
            return style
        }

        internal fun check(language: String) =
            require(language.isNotEmpty() && language.all { it.isLetterOrDigit() || it in "-_" }) { "bad language $language" }

        // The bundled style asks for Japanese names.
        internal fun localized(json: String, language: String): String {
            check(language)
            return json.replace("\"name:ja\"", "\"name:$language\"")
        }
    }
}

// What a style expression can see: the zoom and one feature.
internal class StyleScope(val zoom: Double, val type: Int = 0, val props: Map<String, Any> = emptyMap())

internal typealias Expr = (StyleScope) -> Any?

// One layer of a MapLibre style.
internal class StyleLayer(json: JSONObject) {
    val id: String = json.getString("id")
    val type: String = json.getString("type")
    val sourceLayer: String = json.optString("source-layer")
    private val minZoom = json.optDouble("minzoom", 0.0)
    private val maxZoom = json.optDouble("maxzoom", 99.0)
    // Attributes the filter reads, and all the layer reads; the rest are skipped when decoding tiles.
    val filterKeys = sortedSetOf<String>()
    val keys = sortedSetOf<String>()
    private val filter: Expr? = json.opt("filter")?.let { compile(it, false, filterKeys) }
    private val values = HashMap<String, Expr>()
    private val lists = HashMap<String, List<Any>>()

    init {
        for (group in listOf("paint", "layout")) {
            val o = json.optJSONObject(group) ?: continue
            for (k in o.keys()) {
                val v = o.get(k)
                if (v is JSONArray && (v.get(0) is Number || k == "text-font")) lists[k] = List(v.length()) { v.get(it) }
                else values[k] = compile(v, k.endsWith("-color"), keys)
            }
        }
        keys += filterKeys
    }

    fun visible(zoom: Double) = zoom >= minZoom && zoom < maxZoom
    // Whether it is ever drawn from tiles of zoom z, which serve z up to z + 1 (see tileZoom), the finest all beyond.
    fun drawnFrom(z: Int) = z < maxZoom && (z >= MapTiles.MAX_ZOOM || z + 1 > minZoom)
    fun matches(scope: StyleScope) = filter == null || filter.invoke(scope) == true
    fun has(key: String) = key in values
    fun number(key: String, scope: StyleScope, default: Double) = values[key]?.invoke(scope) as? Double ?: default
    fun color(key: String, scope: StyleScope, default: Int) = values[key]?.invoke(scope) as? Int ?: default
    fun text(key: String, scope: StyleScope, default: String = "") = values[key]?.invoke(scope)?.let(::styleText) ?: default
    fun flag(key: String) = values[key]?.invoke(StyleScope(0.0)) == true
    fun numbers(key: String) = lists[key]?.map { (it as Number).toDouble() }
    fun font() = lists["text-font"]?.firstOrNull()?.toString().orEmpty()
}

internal fun parseStyle(text: String): List<StyleLayer> {
    val layers = JSONObject(text).getJSONArray("layers")
    return List(layers.length()) { StyleLayer(layers.getJSONObject(it)) }.also { all ->
        // Tiles hold the buildings of one layer.
        require(all.count { it.type == "fill-extrusion" } <= 1) { "more than one fill-extrusion layer" }
    }
}

private fun styleText(v: Any) = if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()

// The part of MapLibre's expression language that the bundled style uses. Anything else fails at load.
internal fun compile(json: Any, color: Boolean, keys: MutableSet<String>): Expr {
    if (json is Number) return json.toDouble().let { v -> { v } }
    if (json is String) return (if (color) parseColor(json) else json).let { v -> { v } }
    if (json !is JSONArray) return { json }
    val op = json.getString(0)
    fun arg(i: Int) = compile(json.get(i), color, keys)
    val rest by lazy { (1 until json.length()).map(::arg) }
    fun compare(test: (Double, Double) -> Boolean): Expr {
        val (a, b) = rest
        return { s ->
            val x = a(s)
            val y = b(s)
            x is Double && y is Double && test(x, y)
        }
    }
    return when (op) {
        "get" -> json.getString(1).let { k -> keys += k; { s -> s.props[k] } }
        "has" -> json.getString(1).let { k -> keys += k; { s -> k in s.props } }
        "zoom" -> { s -> s.zoom }
        "geometry-type" -> { s -> when (s.type) { 1 -> "Point"; 2 -> "LineString"; else -> "Polygon" } }
        "typeof" -> rest[0].let { v -> { s -> when (v(s)) { is Double -> "number"; is String -> "string"; is Boolean -> "boolean"; else -> "null" } } }
        "to-string" -> rest[0].let { v -> { s -> v(s)?.let(::styleText).orEmpty() } }
        "==" -> rest.let { (a, b) -> { s -> a(s) == b(s) } }
        "!=" -> rest.let { (a, b) -> { s -> a(s) != b(s) } }
        ">=" -> compare { x, y -> x >= y }
        "<=" -> compare { x, y -> x <= y }
        ">" -> compare { x, y -> x > y }
        "<" -> compare { x, y -> x < y }
        "!" -> rest[0].let { v -> { s -> v(s) != true } }
        "all" -> rest.let { all -> { s -> all.all { it(s) == true } } }
        "any" -> rest.let { all -> { s -> all.any { it(s) == true } } }
        "coalesce" -> rest.let { all -> { s -> all.firstNotNullOfOrNull { it(s) } } }
        "concat" -> rest.let { all -> { s -> all.joinToString("") { it(s)?.let(::styleText).orEmpty() } } }
        "match" -> {
            val input = arg(1)
            val table = HashMap<Any, Expr>()
            for (i in 2 until json.length() - 1 step 2) {
                val label = json.get(i)
                val labels = if (label is JSONArray) List(label.length()) { label.get(it) } else listOf(label)
                val out = arg(i + 1)
                labels.forEach { table.putIfAbsent(if (it is Number) it.toDouble() else it, out) }
            }
            val other = arg(json.length() - 1)
            ({ s -> (input(s)?.let { table[it] } ?: other)(s) })
        }
        "step" -> {
            val input = arg(1)
            val outs = (2 until json.length() step 2).map(::arg)
            val stops = (3 until json.length() step 2).map { json.getDouble(it) }
            ({ s -> (input(s) as? Double)?.let { v -> outs[stops.count { it <= v }](s) } })
        }
        "interpolate" -> {
            val curve = json.getJSONArray(1)
            val base = if (curve.getString(0) == "exponential") curve.getDouble(1) else 1.0
            val input = arg(2)
            val stops = (3 until json.length() step 2).map { json.getDouble(it) }
            val outs = (4 until json.length() step 2).map(::arg)
            ({ s ->
                (input(s) as? Double)?.let { v ->
                    val i = stops.count { it <= v }
                    when (i) {
                        0 -> outs.first()(s)
                        stops.size -> outs.last()(s)
                        else -> {
                            val span = stops[i] - stops[i - 1]
                            val at = v - stops[i - 1]
                            val t = if (base == 1.0) at / span else (base.pow(at) - 1) / (base.pow(span) - 1)
                            mix(outs[i - 1](s), outs[i](s), t)
                        }
                    }
                }
            })
        }
        else -> throw IllegalArgumentException("unsupported style expression $op")
    }
}

private fun mix(a: Any?, b: Any?, t: Double): Any? = when {
    a is Double && b is Double -> a + (b - a) * t
    a is Int && b is Int -> {
        fun alpha(c: Int) = (c ushr 24) / 255.0
        val out = alpha(a) + (alpha(b) - alpha(a)) * t
        // Premultiplied, as MapLibre blends.
        fun channel(shift: Int): Int {
            val x = (a shr shift and 255) * alpha(a)
            val y = (b shr shift and 255) * alpha(b)
            return if (out <= 0) 0 else ((x + (y - x) * t) / out).roundToInt().coerceIn(0, 255)
        }
        argb(out, channel(16), channel(8), channel(0))
    }
    else -> a
}

private fun argb(alpha: Double, r: Int, g: Int, b: Int) = ((alpha * 255).roundToInt() shl 24) or (r shl 16) or (g shl 8) or b

// CSS colors as styles write them: #rgb, #rrggbb, rgb[a]() and hsl[a](), as ARGB.
internal fun parseColor(text: String): Int {
    if (text.startsWith("#")) {
        val hex = text.drop(1).let { if (it.length == 3) it.map { c -> "$c$c" }.joinToString("") else it }
        require(hex.length == 6) { "unsupported color $text" }
        return 0xFF000000.toInt() or hex.toInt(16)
    }
    val v = text.substringAfter('(').substringBefore(')').split(',').map { it.trim().removeSuffix("%").toDouble() }
    val alpha = v.getOrElse(3) { 1.0 }
    if (text.startsWith("rgb")) return argb(alpha, v[0].roundToInt(), v[1].roundToInt(), v[2].roundToInt())
    require(text.startsWith("hsl")) { "unsupported color $text" }
    val l = v[2] / 100
    val c = (1 - abs(2 * l - 1)) * v[1] / 100
    val h = v[0] / 60
    val x = c * (1 - abs(h % 2 - 1))
    val (r, g, b) = when (h.toInt()) {
        0 -> Triple(c, x, 0.0)
        1 -> Triple(x, c, 0.0)
        2 -> Triple(0.0, c, x)
        3 -> Triple(0.0, x, c)
        4 -> Triple(x, 0.0, c)
        else -> Triple(c, 0.0, x)
    }
    fun byte(n: Double) = ((n + l - c / 2) * 255).roundToInt().coerceIn(0, 255)
    return argb(alpha, byte(r), byte(g), byte(b))
}
