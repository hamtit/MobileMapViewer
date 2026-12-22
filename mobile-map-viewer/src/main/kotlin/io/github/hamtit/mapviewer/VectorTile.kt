package io.github.hamtit.mapviewer

// One feature: x, y pairs in tile units, split into parts (lines or rings) by where each part ends.
internal class TileFeature(val type: Int, val points: IntArray, val ends: IntArray, val props: Map<String, Any>) {
    val minX: Int
    val minY: Int
    val maxX: Int
    val maxY: Int

    init {
        var x0 = Int.MAX_VALUE
        var y0 = Int.MAX_VALUE
        var x1 = Int.MIN_VALUE
        var y1 = Int.MIN_VALUE
        for (i in points.indices step 2) {
            val x = points[i]
            val y = points[i + 1]
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        minX = x0; minY = y0; maxX = x1; maxY = y1
    }
}

// A decoded Mapbox Vector Tile, its features already sorted into the style layers that draw them.
internal class VectorTile(val layers: Array<List<TileFeature>>) {
    companion object {
        // Coordinates are normalized to this many units per tile.
        const val EXTENT = 4096
        // Features, names, values and attributes in one tile. Central Tokyo and Osaka hold under half
        // of this; more would be a broken tile that could use up the memory.
        private const val MAX_ITEMS = 500_000
        private const val MAX_POINTS = 1_000_000

        // z: the tile's zoom. Layers that are not drawn there stay empty.
        fun decode(bytes: ByteArray, style: List<StyleLayer>, z: Int): VectorTile {
            val out = Array(style.size) { ArrayList<TileFeature>() }
            val tile = Pbf(bytes, 0, bytes.size)
            val budget = Budget(MAX_ITEMS, MAX_POINTS)
            while (tile.next()) if (tile.field == 3) decodeLayer(tile.message(), style, z, out, budget) else tile.skip()
            return VectorTile(Array(style.size) { out[it] })
        }

        private class Budget(private var items: Int, private var points: Int) {
            fun spend() = require(--items >= 0) { "too much in one tile" }
            fun points(n: Int) {
                require(n in 0..points) { "too many points in one tile" }
                points -= n
            }
        }

        private fun decodeLayer(layer: Pbf, style: List<StyleLayer>, z: Int, out: Array<ArrayList<TileFeature>>, budget: Budget) {
            // Looked up first, so that nothing is kept for layers that are not drawn.
            val name = layer.copy().let { p ->
                var found = ""
                while (p.next()) if (p.field == 1) found = p.string() else p.skip()
                found
            }
            val users = style.indices.filter { style[it].sourceLayer == name && style[it].drawnFrom(z) }
            if (users.isEmpty()) return
            var extent = EXTENT
            val names = ArrayList<String>()
            val values = ArrayList<Any?>()
            val features = ArrayList<Pbf>()
            while (layer.next()) when (layer.field) {
                2 -> { budget.spend(); features += layer.message() }
                3 -> { budget.spend(); names += layer.string() }
                4 -> { budget.spend(); values += value(layer.message()) }
                5 -> extent = layer.varint().toInt()
                else -> layer.skip()
            }
            require(extent > 0) { "bad extent" }
            val used = users.flatMapTo(HashSet()) { style[it].keys }
            val wanted = BooleanArray(names.size) { names[it] in used }
            val filterKeys = users.flatMapTo(sortedSetOf()) { style[it].filterKeys }.toList()
            // Few distinct attribute combinations occur, so each is run through the filters once.
            val matched = HashMap<List<Any?>, List<Int>>()
            for (f in features) {
                var type = 0
                var geometry: Pbf? = null
                val props = HashMap<String, Any>()
                while (f.next()) when (f.field) {
                    2 -> {
                        val tags = f.message()
                        while (tags.more()) {
                            val k = tags.varint().toInt()
                            val v = tags.varint().toInt()
                            if (wanted[k]) values[v]?.let { budget.spend(); props[names[k]] = it }
                        }
                    }
                    3 -> type = f.varint().toInt()
                    4 -> geometry = f.message()
                    else -> f.skip()
                }
                val at = matched.getOrPut(filterKeys.map { props[it] } + type) {
                    val scope = StyleScope(0.0, type, props)
                    users.filter { style[it].matches(scope) }
                }
                if (at.isEmpty() || geometry == null) continue
                val feature = geometry(geometry, type, extent, props, budget) ?: continue
                at.forEach { out[it] += feature }
            }
        }

        private fun value(p: Pbf): Any? {
            var v: Any? = null
            while (p.next()) when (p.field) {
                1 -> v = p.string()
                2 -> v = Float.fromBits(p.fixed(4).toInt()).toDouble()
                3 -> v = Double.fromBits(p.fixed(8))
                4, 5 -> v = p.varint().toDouble()
                6 -> v = p.varint().let { (it ushr 1) xor -(it and 1) }.toDouble()
                7 -> v = p.varint() != 0L
                else -> p.skip()
            }
            return v
        }

        private fun geometry(p: Pbf, type: Int, extent: Int, props: Map<String, Any>, budget: Budget): TileFeature? {
            var points = IntArray(32)
            var n = 0
            val ends = ArrayList<Int>()
            var x = 0
            var y = 0
            while (p.more()) {
                val command = p.varint().toInt()
                val op = command and 7
                if (op == 7) continue
                require(op == 1 || op == 2) { "bad geometry" }
                budget.points(command ushr 3)
                repeat(command ushr 3) {
                    if (op == 1 && n > 0) ends += n
                    x += p.zigzag()
                    y += p.zigzag()
                    if (n == points.size) points = points.copyOf(n * 2)
                    val px = x.toLong() * EXTENT / extent
                    val py = y.toLong() * EXTENT / extent
                    // Shapes run a little past the tile's edge, never by a whole tile.
                    require(px in -EXTENT..2L * EXTENT && py in -EXTENT..2L * EXTENT) { "bad geometry" }
                    points[n++] = px.toInt()
                    points[n++] = py.toInt()
                }
            }
            if (n == 0) return null
            ends += n
            return TileFeature(type, points.copyOf(n), ends.toIntArray(), props)
        }
    }
}

// Reads just enough protobuf for vector tiles. Truncated data throws IndexOutOfBoundsException.
private class Pbf(private val b: ByteArray, private var pos: Int, private val end: Int) {
    var field = 0
        private set
    private var wire = 0

    init {
        if (pos < 0 || end < pos || end > b.size) throw IndexOutOfBoundsException()
    }

    fun more() = pos < end
    fun copy() = Pbf(b, pos, end)
    fun next(): Boolean {
        if (pos >= end) return false
        val key = varint().toInt()
        field = key ushr 3
        wire = key and 7
        return true
    }
    fun varint(): Long {
        var v = 0L
        var shift = 0
        while (true) {
            if (pos >= end || shift > 63) throw IndexOutOfBoundsException()
            val c = b[pos++].toInt()
            v = v or ((c and 127).toLong() shl shift)
            if (c >= 0) return v
            shift += 7
        }
    }
    fun zigzag(): Int = varint().toInt().let { (it ushr 1) xor -(it and 1) }
    fun fixed(size: Int): Long {
        if (end - pos < size) throw IndexOutOfBoundsException()
        var v = 0L
        for (i in 0 until size) v = v or ((b[pos + i].toLong() and 255) shl (8 * i))
        pos += size
        return v
    }
    private fun take(): Int {
        val n = varint()
        if (n < 0 || n > end - pos) throw IndexOutOfBoundsException()
        return pos.also { pos += n.toInt() }
    }
    fun message(): Pbf = take().let { Pbf(b, it, pos) }
    fun string(): String = take().let { String(b, it, pos - it, Charsets.UTF_8) }
    fun skip() {
        when (wire) {
            0 -> varint()
            1 -> fixed(8)
            2 -> take()
            5 -> fixed(4)
            else -> throw IndexOutOfBoundsException()
        }
    }
}
