package io.github.hamtit.mapviewer

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class MapTest {
    private fun eval(json: String, scope: StyleScope, color: Boolean = false) = compile(JSONArray(json), color, HashSet())(scope)

    // Just enough of a protobuf writer to build tiles.
    private class Out {
        val bytes = ByteArrayOutputStream()
        fun varint(n: Int): Out { var v = n; while (v ushr 7 != 0) { bytes.write(v and 127 or 128); v = v ushr 7 }; bytes.write(v); return this }
        fun number(field: Int, v: Int) = varint(field shl 3).varint(v)
        fun data(field: Int, b: ByteArray): Out { varint(field shl 3 or 2).varint(b.size); bytes.write(b); return this }
        fun packed(field: Int, vararg v: Int) = data(field, Out().also { o -> v.forEach { o.varint(it) } }.done())
        fun done(): ByteArray = bytes.toByteArray()
    }

    private fun roadTile(extent: Int = 4096): ByteArray {
        // Move to (2, 2), then line by (+3, -1).
        val road = Out().packed(2, 0, 0, 1, 1).number(3, 2).packed(4, 9, 4, 4, 10, 6, 1).done()
        val path = Out().packed(2, 0, 2).number(3, 2).packed(4, 9, 4, 4, 10, 6, 1).done()
        val layer = Out().data(1, "transportation".toByteArray()).data(2, road).data(2, path)
            .data(3, "class".toByteArray()).data(3, "unused".toByteArray())
            .data(4, Out().data(1, "minor".toByteArray()).done()).data(4, Out().number(4, 7).done())
            .data(4, Out().data(1, "path".toByteArray()).done()).number(5, extent).done()
        return Out().data(3, layer).done()
    }

    private val style = parseStyle("""{"layers":[
        {"id":"minor","type":"line","source-layer":"transportation","filter":["==",["get","class"],"minor"]},
        {"id":"lines","type":"line","source-layer":"transportation"},
        {"id":"other","type":"line","source-layer":"water"}]}""")

    @Test fun tileFeaturesGoToTheLayersThatDrawThem() {
        val tile = VectorTile.decode(roadTile(), style, 14)
        assertEquals(listOf(1, 2, 0), tile.layers.map { it.size })
        val f = tile.layers[0].single()
        assertArrayEquals(intArrayOf(2, 2, 5, 1), f.points)
        assertArrayEquals(intArrayOf(4), f.ends)
        assertEquals(mapOf("class" to "minor"), f.props)
        assertEquals(listOf(2, 1, 5, 2), listOf(f.minX, f.minY, f.maxX, f.maxY))
    }

    @Test fun otherExtentsAreNormalized() =
        assertArrayEquals(intArrayOf(16, 16, 40, 8), VectorTile.decode(roadTile(512), style, 14).layers[0].single().points)

    @Test fun layersNotDrawnFromTheTilesZoomStayEmpty() {
        val zoomed = parseStyle("""{"layers":[
            {"id":"below","type":"line","source-layer":"transportation","maxzoom":14},
            {"id":"from","type":"line","source-layer":"transportation","minzoom":14},
            {"id":"fine","type":"line","source-layer":"transportation","minzoom":17},
            {"id":"part","type":"line","source-layer":"transportation","minzoom":13.5,"maxzoom":14.5}]}""")
        fun sizes(z: Int) = VectorTile.decode(roadTile(), zoomed, z).layers.map { it.size }
        assertEquals(listOf(2, 0, 0, 0), sizes(12))
        assertEquals(listOf(2, 0, 0, 2), sizes(13))
        // The finest tiles serve all zooms beyond.
        assertEquals(listOf(0, 2, 2, 2), sizes(14))
    }

    @Test fun emptyTileIsBlankAndTruncatedTileFails() {
        assertTrue(VectorTile.decode(ByteArray(0), style, 14).layers.all { it.isEmpty() })
        assertThrows(IndexOutOfBoundsException::class.java) { VectorTile.decode(roadTile().copyOf(60), style, 14) }
    }

    @Test fun shapesFarOutsideTheTileAreRefused() {
        // Move to (65536, 0).
        val far = Out().number(3, 2).packed(4, 9, 131072, 0).done()
        val layer = Out().data(1, "transportation".toByteArray()).data(2, far).done()
        assertThrows(IllegalArgumentException::class.java) { VectorTile.decode(Out().data(3, layer).done(), style, 14) }
    }

    @Test fun tilesWithTooManyPointsAreRefused() {
        // 1,000,001 points that never move, after a move to (0, 0).
        val count = 1_000_001
        val path = Out().varint(9).varint(0).varint(0).varint(count shl 3 or 2).also { o -> repeat(count) { o.varint(0).varint(0) } }.done()
        val layer = Out().data(1, "transportation".toByteArray()).data(2, Out().number(3, 2).data(4, path).done()).done()
        val e = assertThrows(IllegalArgumentException::class.java) { VectorTile.decode(Out().data(3, layer).done(), style, 14) }
        assertEquals("too many points in one tile", e.message)
    }

    @Test fun overfullTilesAreRefusedUnlessTheirLayerIsNotDrawn() {
        fun tile(name: String): ByteArray {
            val layer = Out().data(1, name.toByteArray())
            repeat(500_001) { layer.data(2, ByteArray(0)) }
            return Out().data(3, layer.done()).done()
        }
        assertThrows(IllegalArgumentException::class.java) { VectorTile.decode(tile("water"), style, 14) }
        assertTrue(VectorTile.decode(tile("unused"), style, 14).layers.all { it.isEmpty() })
    }

    @Test fun expressionsFollowTheStyleSpec() {
        val s = StyleScope(13.0, 2, mapOf("class" to "rail", "rank" to 7.0))
        assertEquals(true, eval("""["match",["get","class"],["bus","rail"],true,false]""", s))
        assertEquals(false, eval("""[">=",["get","missing"],1]""", s))
        assertEquals("road_7", eval("""["concat","road_",["get","rank"]]""", s))
        assertEquals("rail", eval("""["coalesce",["get","name:ja"],["get","class"]]""", s))
        assertEquals("line", eval("""["step",["zoom"],"point",13,"line"]""", s))
        assertEquals(15.0, eval("""["interpolate",["linear"],["zoom"],12,10,14,20]""", s))
        assertEquals(10 + 10 / 3.0, eval("""["interpolate",["exponential",2],["zoom"],12,10,14,20]""", s) as Double, 1e-9)
        assertEquals(20.0, eval("""["interpolate",["linear"],["zoom"],1,10,3,20]""", s))
    }

    @Test fun colorsAreReadAndBlended() {
        assertEquals(0xFFFFEEAA.toInt(), parseColor("#fea"))
        assertEquals(0x80010203.toInt(), parseColor("rgba(1, 2, 3, 0.5)"))
        assertEquals(0xFFFF0000.toInt(), parseColor("hsl(0,100%,50%)"))
        assertEquals(0xFF808080.toInt(), eval("""["interpolate",["linear"],["zoom"],0,"#000",2,"#fff"]""", StyleScope(1.0), color = true))
    }

    @Test fun bundledStyleLoads() {
        val layers = parseStyle(File("src/main/assets/mobile-map-viewer/style.json").readText())
        assertTrue(layers.size > 100)
        assertEquals(setOf("background", "raster", "fill", "fill-extrusion", "line", "symbol"), layers.map { it.type }.toSet())
        val station = layers.first { it.id == "poi_transit" }
        assertEquals("新今宮", station.text("text-field", StyleScope(16.0, 1, mapOf("name:ja" to "新今宮", "name" to "Shin-Imamiya"))))
    }

    @Test fun stylesWithSeveralBuildingLayersAreRefused() {
        val layer = """{"id":"b","type":"fill-extrusion","source-layer":"building"}"""
        assertEquals(1, parseStyle("""{"layers":[$layer]}""").size)
        assertThrows(IllegalArgumentException::class.java) { parseStyle("""{"layers":[$layer,$layer]}""") }
    }

    @Test fun namesComeInTheChosenLanguage() {
        val json = File("src/main/assets/mobile-map-viewer/style.json").readText()
        val station = parseStyle(MapStyle.localized(json, "en")).first { it.id == "poi_transit" }
        fun name(vararg props: Pair<String, Any>) = station.text("text-field", StyleScope(16.0, 1, mapOf(*props)))
        assertEquals("Shin-Imamiya", name("name:ja" to "新今宮", "name:en" to "Shin-Imamiya", "name" to "新今宮駅"))
        // Without one, the local name.
        assertEquals("新今宮駅", name("name:ja" to "新今宮", "name" to "新今宮駅"))
        assertThrows(IllegalArgumentException::class.java) { MapStyle.localized(json, "en\",") }
    }

    @Test fun tilesComeOnlyFromTheHostsAllowed() {
        val s = MapSource("https://a.example/planet", "")
        assertTrue(s.allows("https://a.example/{z}/{x}/{y}.pbf"))
        for (bad in listOf(
            "http://a.example/{z}/{x}/{y}.pbf", "https://b.example/{z}/{x}/{y}.pbf", "https://a.example:8443/{z}/{x}/{y}.pbf",
            "https://u@a.example/{z}/{x}/{y}.pbf", "https://a.example/{z}/{x}.pbf", "nonsense",
        )) assertFalse(bad, s.allows(bad))
        val two = MapSource("https://a.example/planet", "", tileHosts = setOf("tiles.example:8443"))
        assertTrue(two.allows("https://tiles.example:8443/{z}/{x}/{y}.pbf"))
        assertFalse(two.allows("https://a.example/{z}/{x}/{y}.pbf"))
        assertThrows(IllegalArgumentException::class.java) { MapSource("http://a.example/planet", "") }
    }

    @Test fun mercatorRoundTrips() {
        assertEquals(0.5, mercatorY(0.0), 1e-12)
        assertEquals(34.65, mercatorLat(mercatorY(34.65)), 1e-9)
        assertEquals(135.503, mercatorLon(mercatorX(135.503)), 1e-9)
        assertEquals(listOf(4, 14, 14), listOf(4.9, 14.0, 19.5).map(::tileZoom))
    }

    @Test fun walkFindsPointsAndBends() {
        val w = Walk(floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f))
        assertEquals(20f, w.length, 0f)
        w.seek(15f)
        assertEquals(listOf(10f, 5f, 90f), listOf(w.x, w.y, w.angle))
        assertEquals(90f, w.turn(2f, 18f), 0f)
        assertEquals(0f, w.turn(1f, 9f), 0f)
    }

    private fun covered(points: IntArray, triangles: IntArray) = (triangles.indices step 3).sumOf { i ->
        val t = IntArray(6) { points[2 * triangles[i + it / 2] + it % 2] }
        area(t, 0, 6).also { assertTrue(it > 0) }
    }

    @Test fun polygonsWithHolesAreTriangulated() {
        // An L, given counterclockwise.
        val l = intArrayOf(0, 0, 0, 20, 10, 20, 10, 10, 20, 10, 20, 0)
        assertEquals(2L * 300, covered(l, triangulate(l, intArrayOf(12))))
        // A square with two holes, one behind the other.
        val holed = intArrayOf(0, 0, 100, 0, 100, 100, 0, 100, 20, 20, 20, 40, 40, 40, 40, 20, 60, 30, 60, 50, 80, 50, 80, 30)
        assertEquals(2L * (10000 - 400 - 400), covered(holed, triangulate(holed, intArrayOf(8, 16, 24))))
    }

    // A square with its corners at from and to, clockwise.
    private fun square(from: Int, to: Int, vararg props: Pair<String, Any>) =
        TileFeature(3, intArrayOf(from, from, to, from, to, to, from, to), intArrayOf(8), mapOf(*props))

    private val extrusion = parseStyle("""{"layers":[{"id":"b","type":"fill-extrusion","source-layer":"building",
        "paint":{"fill-extrusion-base":["get","render_min_height"],"fill-extrusion-height":["get","render_height"]}}]}""").single()

    @Test fun buildingsGetRoofsAndOutwardWalls() {
        val mesh = BuildingMesh.build(listOf(square(100, 200, "render_height" to 30.0, "render_min_height" to 5.0)), extrusion)!!
        val cell = mesh.cells.single()
        assertEquals(30f, cell.top, 0f)
        // Two triangles for the roof and for each wall.
        assertEquals(3 * (2 + 4 * 2), cell.count)
        assertEquals((4 + 4 * 4) * BuildingMesh.STRIDE, mesh.data!!.vertices.limit())
        for (v in 4 until 20) {
            val at = v * BuildingMesh.STRIDE
            // Outward: the normal and the way from the square's middle point the same way.
            val x = mesh.data!!.vertices.getShort(at) - 150
            val y = mesh.data!!.vertices.getShort(at + 2) - 150
            assertTrue(x * mesh.data!!.vertices.get(at + 8) + y * mesh.data!!.vertices.get(at + 9) > 0)
            assertTrue(mesh.data!!.vertices.getFloat(at + 4) in setOf(5f, 30f))
        }
    }

    @Test fun flatOrCutOffBuildingsAddNoWalls() {
        assertNull(BuildingMesh.build(listOf(square(100, 200, "render_height" to 0.0)), extrusion))
        // The neighbour's building, and one cut off past the edge: only two of its walls are real.
        assertNull(BuildingMesh.build(listOf(square(4100, 4160, "render_height" to 9.0)), extrusion))
        assertEquals(3 * (2 + 2 * 2), BuildingMesh.build(listOf(square(4000, 4160, "render_height" to 9.0)), extrusion)!!.cells.single().count)
    }

    @Test fun brokenBuildingsAreLeftOut() {
        val good = square(100, 200, "render_height" to 9.0)
        val mesh = BuildingMesh.build(listOf(square(300, 400, "render_height" to Double.NaN), good), extrusion)!!
        assertEquals(3 * (2 + 4 * 2), mesh.cells.single().count)
        // Cutting up a roof stops once the work allowed is used up.
        val l = intArrayOf(0, 0, 20, 0, 20, 10, 10, 10, 10, 20, 0, 20)
        assertTrue(triangulate(l, intArrayOf(12), Work(3)).size < triangulate(l, intArrayOf(12)).size)
    }

    private fun camera(bearing: Double = 0.0, pitch: Double = 0.0) =
        MapCamera(mercatorX(135.5), mercatorY(34.7), 16.0, bearing, pitch, 1000, 1200, 2.5f)

    @Test fun groundAndScreenAgree() {
        val c = camera(30.0, 60.0)
        for ((sx, sy) in listOf(0.0 to 0.0, 1000.0 to 0.0, 300.0 to 900.0, 500.0 to 600.0)) {
            val (gx, gy) = c.ground(sx, sy)
            val tx = c.turnedX(gx, gy)
            val ty = c.turnedY(gx, gy)
            assertEquals(sx, c.screenX(tx, ty), 1e-6)
            assertEquals(sy, c.screenY(ty), 1e-6)
            // What OpenGL is given lands on the same spot.
            val m = c.matrix()
            fun clip(row: Int) = m[row] * gx + m[4 + row] * gy + m[12 + row]
            assertEquals(sx, (clip(0) / clip(3) + 1) / 2 * 1000, 0.01)
            assertEquals(sy, (1 - clip(1) / clip(3)) / 2 * 1200, 0.01)
            assertTrue(clip(2) / clip(3) in -1.0..1.0)
        }
        // With the map turned 30 degrees, up the screen is north-north-east.
        val (gx, gy) = c.ground(500.0, 0.0)
        assertEquals(30.0, Math.toDegrees(kotlin.math.atan2(gx, -gy)), 1e-6)
    }

    @Test fun viewKnowsWhatItSees() {
        val flat = camera()
        assertTrue(flat.sees(490.0, 0.0, 600.0, 10.0))
        assertFalse(flat.sees(510.0, 0.0, 600.0, 10.0))
        assertTrue(flat.sees(510.0, 0.0, 600.0, 10.0, margin = 20.0))
        val tilted = camera(pitch = 60.0)
        // Tilting brings in far ground, and a tower whose foot is below the screen.
        assertTrue(tilted.sees(-10.0, -2500.0, 10.0, -2400.0))
        assertFalse(tilted.sees(-10.0, 900.0, 10.0, 950.0))
        assertTrue(tilted.seesTall(-10.0, 900.0, 10.0, 950.0, 500.0))
        assertTrue(tilted.nearest(-10.0, -2500.0, 10.0, -2400.0) > 2)
        assertEquals(1.0, flat.nearest(-10.0, -500.0, 10.0, -400.0), 0.0)
    }

    @Test fun circleFillsMoreOfTheViewWhenTilted() {
        assertEquals(0.5, camera().fill(250.0, 500.0, 600.0), 1e-9)
        assertTrue(camera(pitch = 60.0).fill(250.0, 500.0, 600.0) > 0.5)
        assertEquals(Double.POSITIVE_INFINITY, camera(pitch = 60.0).fill(3000.0, 500.0, 600.0), 0.0)
    }
}
