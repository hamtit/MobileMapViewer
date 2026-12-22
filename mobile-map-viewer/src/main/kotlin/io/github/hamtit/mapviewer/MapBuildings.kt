package io.github.hamtit.mapviewer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

// The buildings of one tile as triangles, sorted into squares so that those out of view can be left out.
// A vertex is x, y (shorts, tile units), height (float, meters), then as signed bytes the outward normal's
// x and y (both 0 on a roof) and how light the wall is there (0..127), and a spare byte.
// data goes once the GPU has it: a city's worth is far too much to keep twice.
internal class BuildingMesh(@Volatile var data: Data?, val cells: List<Cell>) {
    class Data(val vertices: ByteBuffer, val indices: IntBuffer)
    val bytes = data?.let { it.vertices.limit() + 4 * it.indices.limit() } ?: 0

    // One square: where its buildings reach, in tile units and meters, and its run of indices.
    class Cell(val minX: Int, val minY: Int, val maxX: Int, val maxY: Int, val top: Float, val first: Int, val count: Int)

    companion object {
        const val STRIDE = 12
        private const val CELLS = 8
        // Taller than anything standing; a broken tile must not fill the view.
        private const val MAX_HEIGHT = 1000.0
        // Corners of one building. Cutting up a roof takes time with their square.
        private const val MAX_CORNERS = 5000

        // For a whole tile, well above what central Tokyo takes. More would be a broken tile that could
        // use up the time or the memory.
        const val MAX_WORK = 50_000_000L
        private const val MAX_VERTICES = 1_000_000

        // Null when there are none, or too much of them.
        fun build(features: List<TileFeature>, layer: StyleLayer): BuildingMesh? {
            val size = VectorTile.EXTENT / CELLS
            // One feature holds all the buildings of the same height, so they are taken apart first.
            val grid = Array(CELLS * CELLS) { ArrayList<Building>() }
            for (f in features) {
                if (f.type != 3) continue
                val scope = StyleScope(MapTiles.MAX_ZOOM.toDouble(), f.type, f.props)
                val height = layer.number("fill-extrusion-height", scope, 0.0).coerceIn(0.0, MAX_HEIGHT).toFloat()
                val base = layer.number("fill-extrusion-base", scope, 0.0).coerceIn(0.0, MAX_HEIGHT).toFloat()
                // Not a number is never more than another.
                if (!(height > base)) continue
                for (rings in polygons(f)) {
                    if (rings.sumOf { it.second - it.first } > 2 * MAX_CORNERS) continue
                    val b = Building(f.points, rings, base, height)
                    val cx = ((b.minX + b.maxX) / 2 / size).coerceIn(0, CELLS - 1)
                    val cy = ((b.minY + b.maxY) / 2 / size).coerceIn(0, CELLS - 1)
                    grid[cy * CELLS + cx] += b
                }
            }
            val out = Builder()
            val cells = ArrayList<Cell>()
            for (group in grid) {
                if (group.isEmpty()) continue
                val first = out.indexCount
                for (b in group) if (!out.add(b)) return null
                cells += Cell(
                    group.minOf { it.minX }, group.minOf { it.minY }, group.maxOf { it.maxX }, group.maxOf { it.maxY },
                    group.maxOf { it.height }, first, out.indexCount - first,
                )
            }
            return if (cells.isEmpty()) null else BuildingMesh(Data(out.vertices(), out.indices()), cells)
        }
    }

    // One polygon: its rings, the outside first, as (from, to) in points.
    private class Building(val points: IntArray, val rings: List<Pair<Int, Int>>, val base: Float, val height: Float) {
        private val outside = rings[0]
        val minX = bound(0, ::minOf)
        val minY = bound(1, ::minOf)
        val maxX = bound(0, ::maxOf)
        val maxY = bound(1, ::maxOf)

        private inline fun bound(axis: Int, pick: (Int, Int) -> Int): Int {
            var v = points[outside.first + axis]
            for (i in outside.first + axis until outside.second step 2) v = pick(v, points[i])
            return v
        }
    }

    private class Builder {
        private val work = Work(MAX_WORK)
        private var bytes = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder())
        private var ints = IntArray(16 * 1024)
        var indexCount = 0
            private set
        private var vertexCount = 0

        private fun vertex(x: Int, y: Int, z: Float, nx: Int, ny: Int, light: Int) {
            if (bytes.remaining() < STRIDE) bytes = copy(bytes.capacity() * 2)
            bytes.putShort(x.toShort()).putShort(y.toShort()).putFloat(z)
                .put(nx.toByte()).put(ny.toByte()).put(light.toByte()).put(0)
            vertexCount++
        }

        private fun triangle(a: Int, b: Int, c: Int) {
            if (indexCount + 3 > ints.size) ints = ints.copyOf(ints.size * 2)
            ints[indexCount++] = a
            ints[indexCount++] = b
            ints[indexCount++] = c
        }

        // False when the tile has used up what it may.
        fun add(b: Building): Boolean {
            val start = vertexCount
            val corners = b.rings.flatMap { (from, to) -> (from until to).toList() }
            val flat = IntArray(corners.size) { b.points[corners[it]] }
            for (i in flat.indices step 2) vertex(flat[i], flat[i + 1], b.height, 0, 0, 127)
            var n = 0
            val ends = IntArray(b.rings.size) { n += b.rings[it].second - b.rings[it].first; n }
            val roof = triangulate(flat, ends, work)
            if (work.left <= 0 || vertexCount > MAX_VERTICES) return false
            for (i in roof.indices step 3) triangle(start + roof[i], start + roof[i + 1], start + roof[i + 2])
            for ((from, to) in b.rings) walls(b.points, from, to, b.base, b.height)
            return vertexCount <= MAX_VERTICES
        }

        private fun walls(p: IntArray, from: Int, to: Int, base: Float, height: Float) {
            // Walls darken towards the ground, by MapLibre's formula.
            val shade = { t: Float -> (((t + base) * sqrt(height / 150)).coerceIn(0.84f, 1f) * 127).roundToInt() }
            var j = to - 2
            for (i in from until to step 2) {
                val x0 = p[j]
                val y0 = p[j + 1]
                val x1 = p[i]
                val y1 = p[i + 1]
                j = i
                if (x0 == x1 && y0 == y1) continue
                // Where the tile's data was cut off there is no wall.
                if (x0 == x1 && (x0 < 0 || x0 > VectorTile.EXTENT) || y0 == y1 && (y0 < 0 || y0 > VectorTile.EXTENT)) continue
                val dx = (x1 - x0).toDouble()
                val dy = (y1 - y0).toDouble()
                val length = hypot(dx, dy)
                // Outer rings run clockwise on the map and holes the other way, so outside is always to the left.
                val nx = (dy / length * 127).roundToInt()
                val ny = (-dx / length * 127).roundToInt()
                val v = vertexCount
                vertex(x0, y0, base, nx, ny, shade(0f))
                vertex(x1, y1, base, nx, ny, shade(0f))
                vertex(x0, y0, height, nx, ny, shade(1f))
                vertex(x1, y1, height, nx, ny, shade(1f))
                triangle(v, v + 1, v + 2)
                triangle(v + 1, v + 3, v + 2)
            }
        }

        private fun copy(size: Int): ByteBuffer {
            bytes.flip()
            return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also { it.put(bytes) }
        }

        fun vertices() = copy(bytes.position()).also { it.flip() }
        fun indices(): IntBuffer = ByteBuffer.allocateDirect(indexCount * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            .also { it.put(ints, 0, indexCount).flip() }
    }
}

// Splits a feature into polygons, each a list of rings (from, to in points) whose first is the outside.
private fun polygons(f: TileFeature): List<List<Pair<Int, Int>>> {
    val out = ArrayList<ArrayList<Pair<Int, Int>>>()
    var from = 0
    var outer = 0
    for (end in f.ends) {
        val ring = from to end
        from = end
        if (ring.second - ring.first < 6) continue
        val area = area(f.points, ring.first, ring.second)
        if (area == 0L) continue
        val sign = if (area > 0) 1 else -1
        if (outer == 0) outer = sign
        // Wholly in the neighbour's tile, which draws it.
        val outside = listOf(0, 1).any { k ->
            val v = (ring.first + k until ring.second step 2)
            v.all { f.points[it] < 0 } || v.all { f.points[it] > VectorTile.EXTENT }
        }
        if (sign == outer) out += if (outside) arrayListOf() else arrayListOf(ring)
        else out.lastOrNull()?.let { if (it.isNotEmpty() && !outside) it += ring }
    }
    return out.filter { it.isNotEmpty() }
}

// Steps left before giving up.
internal class Work(var left: Long)

// Twice the area of a ring, positive when it runs clockwise with y down.
internal fun area(p: IntArray, from: Int, to: Int): Long {
    var sum = 0L
    var j = to - 2
    for (i in from until to step 2) {
        sum += p[j].toLong() * p[i + 1] - p[i].toLong() * p[j + 1]
        j = i
    }
    return sum
}

// Cuts a polygon into triangles by clipping ears. points: x, y pairs, the outer ring first and then its
// holes, each ending at ends. Returns corner numbers, three to a triangle; unfinished if work runs out.
internal fun triangulate(points: IntArray, ends: IntArray, work: Work = Work(BuildingMesh.MAX_WORK)): IntArray {
    val n = points.size / 2
    // Holes are joined to the outer ring by a cut there and back, which visits two corners twice.
    val at = IntArray(n + 2 * ends.size)
    val next = IntArray(at.size)
    val prev = IntArray(at.size)
    var used = 0
    fun px(i: Int) = points[2 * at[i]].toLong()
    fun py(i: Int) = points[2 * at[i] + 1].toLong()
    // Above zero when a, b, c turns clockwise.
    fun turn(a: Int, b: Int, c: Int) = (px(b) - px(a)) * (py(c) - py(a)) - (py(b) - py(a)) * (px(c) - px(a))
    fun same(a: Int, b: Int) = px(a) == px(b) && py(a) == py(b)
    fun inside(a: Int, b: Int, c: Int, p: Int) = turn(a, b, p) >= 0 && turn(b, c, p) >= 0 && turn(c, a, p) >= 0

    fun ring(from: Int, to: Int, clockwise: Boolean): Int {
        val count = (to - from) / 2
        val forward = (area(points, from, to) > 0) == clockwise
        val first = used
        for (k in 0 until count) {
            at[used] = from / 2 + if (forward) k else count - 1 - k
            next[used] = first + (k + 1) % count
            prev[used] = first + (k + count - 1) % count
            used++
        }
        return first
    }

    // The outer corner that a hole's leftmost corner can be joined to without crossing an edge.
    fun bridge(hole: Int, outer: Int): Int? {
        val hx = px(hole)
        val hy = py(hole)
        // First the nearest edge straight to the left, then any corner in the way of its nearer end.
        var best = -1
        var edgeX = Double.NEGATIVE_INFINITY
        var p = outer
        do {
            work.left--
            val q = next[p]
            // With y down and the ring clockwise, edges to the left of the inside run upwards.
            if (hy <= py(p) && hy >= py(q) && py(p) != py(q)) {
                val x = px(p) + (hy - py(p)).toDouble() * (px(q) - px(p)) / (py(q) - py(p))
                if (x <= hx && x > edgeX) {
                    edgeX = x
                    best = if (px(p) < px(q)) p else q
                }
            }
            p = q
        } while (p != outer)
        if (best < 0) return null
        val mx = px(best)
        val my = py(best)
        var slope = Double.POSITIVE_INFINITY
        val end = best
        p = best
        do {
            work.left--
            val edge = if (my == hy) edgeX else edgeX + (mx - edgeX) * (py(p) - hy) / (my - hy)
            if (px(p) in mx..hx && px(p) != hx && px(p) >= edge) {
                // Within the triangle of the hole's corner, the edge's crossing and its end.
                val t = (hx - px(p)).toDouble()
                val reach = if (hx == mx) 0.0 else (my - hy) * t / (hx - mx)
                val dy = (py(p) - hy).toDouble()
                val within = if (my >= hy) dy in 0.0..reach else dy in reach..0.0
                val tan = abs(dy) / t
                val open = if (turn(prev[p], p, next[p]) > 0) turn(prev[p], p, hole) >= 0 && turn(p, next[p], hole) >= 0
                    else turn(prev[p], p, hole) >= 0 || turn(p, next[p], hole) >= 0
                if (within && open && (tan < slope || tan == slope && px(p) > px(best))) {
                    slope = tan
                    best = p
                }
            }
            p = next[p]
        } while (p != end)
        return best
    }

    fun copy(i: Int): Int = used++.also { at[it] = at[i] }

    val outer = ring(0, ends[0], true)
    val holes = (1 until ends.size).filter { ends[it] - ends[it - 1] >= 6 }.map { h ->
        val first = ring(ends[h - 1], ends[h], false)
        (first until used).minWith(compareBy({ px(it) }, { py(it) }))
    }.sortedBy { px(it) }
    for (hole in holes) {
        if (work.left <= 0) break
        val b = bridge(hole, outer) ?: continue
        val b2 = copy(b)
        val h2 = copy(hole)
        next[b2] = next[b]; prev[next[b]] = b2
        prev[h2] = prev[hole]; next[prev[hole]] = h2
        next[b] = hole; prev[hole] = b
        next[h2] = b2; prev[b2] = h2
    }

    val out = IntArray(3 * (n + 2 * ends.size))
    var count = 0
    fun drop(i: Int) { next[prev[i]] = next[i]; prev[next[i]] = prev[i] }
    fun ear(i: Int): Boolean {
        val a = prev[i]
        val c = next[i]
        if (turn(a, i, c) <= 0) return false
        val x0 = minOf(px(a), px(i), px(c))
        val x1 = maxOf(px(a), px(i), px(c))
        val y0 = minOf(py(a), py(i), py(c))
        val y1 = maxOf(py(a), py(i), py(c))
        var p = next[c]
        while (p != a) {
            work.left--
            // Only a corner that dents the outline can lie inside an ear.
            if (px(p) in x0..x1 && py(p) in y0..y1 && turn(prev[p], p, next[p]) <= 0 &&
                !same(p, a) && !same(p, i) && !same(p, c) && inside(a, i, c, p)) return false
            p = next[p]
        }
        return true
    }
    var i = outer
    var tried = 0
    var left = 0
    run { var p = outer; do { left++; p = next[p] } while (p != outer) }
    while (left > 2 && work.left > 0) {
        val flat = turn(prev[i], i, next[i]) == 0L
        // Outlines that cross themselves run out of ears; then any outward corner has to do.
        if (flat || ear(i) || tried >= left && (turn(prev[i], i, next[i]) > 0 || tried >= 2 * left)) {
            if (!flat) { out[count++] = at[prev[i]]; out[count++] = at[i]; out[count++] = at[next[i]] }
            drop(i)
            left--
            tried = 0
            // Skipping one gives rounder triangles than fanning out from a corner.
            i = next[next[i]]
        } else {
            tried++
            i = next[i]
        }
    }
    return out.copyOf(count)
}
