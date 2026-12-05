package dev.notecore.canvas.prototype

import kotlin.test.*

class SweptDiscHitPocTest {
    private val frame = FrameToken(SceneId("pressure-hits"), 7, 1, 1, 1, 1)

    private fun catalog(xs: DoubleArray, pressures: FloatArray, transform: Affine2D = Affine2D()): ChunkedBrushPoc {
        val stroke = StrokeObject(ObjectId("pressure"), 1, LayerId("ink"), BrushSpec(BrushKind.PRESSURE, 1, 8.0, -1),
            StrokeSamples.copyOf(xs, DoubleArray(xs.size), pressures, LongArray(xs.size) { it.toLong() }), transform)
        return assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, stroke)).catalog
    }

    private fun rectangle(left: Double, top: Double, right: Double, bottom: Double) =
        SweptDiscGesturePoc.Lasso(listOf(PointD(left, top), PointD(right, top), PointD(right, bottom), PointD(left, bottom)))

    private fun eraser(x: Double, y: Double, radius: Double = 0.5) = SweptDiscGesturePoc.Eraser(listOf(PointD(x, y)), radius)

    @Test fun lowPressureMissesUnpaintedMaximumWidthAndUsesPageSpaceEraserRadius() {
        val narrow = catalog(doubleArrayOf(100.0, 200.0), floatArrayOf(0f, 0f), Affine2D(ty = 100.0))
        assertFalse(assertIs<SweptDiscHitPoc.Complete>(narrow.hitSwept(frame, eraser(150.0, 103.5))).hit)
        assertFalse(assertIs<SweptDiscHitPoc.Complete>(narrow.hitSwept(frame, rectangle(149.0, 103.0, 151.0, 104.0))).hit)
        for ((y, expected) in listOf(101.5 to true, 101.5001 to false)) {
            assertEquals(expected, assertIs<SweptDiscHitPoc.Complete>(narrow.hitSwept(frame, eraser(150.0, y))).hit)
        }
        val nonUniform = catalog(doubleArrayOf(0.0), floatArrayOf(0f), Affine2D(a = -4.0, d = 2.0))
        assertTrue(assertIs<SweptDiscHitPoc.Complete>(nonUniform.hitSwept(frame, eraser(0.0, 2.5))).hit)
        assertFalse(assertIs<SweptDiscHitPoc.Complete>(nonUniform.hitSwept(frame, eraser(0.0, 2.51))).hit)
    }

    @Test fun evenOddLassoContainsOrCrossesClosedInkAndEraserPathDoesNotClose() {
        val dot = catalog(doubleArrayOf(0.0), floatArrayOf(1f))
        for (lasso in listOf(rectangle(-.1, -.1, .1, .1), rectangle(-5.0, -5.0, 5.0, 5.0),
            SweptDiscGesturePoc.Lasso(listOf(PointD(-5.0, 0.0), PointD(-5.0, 8.0), PointD(5.0, 0.0))))) {
            assertTrue(assertIs<SweptDiscHitPoc.Complete>(dot.hitSwept(frame, lasso)).hit)
        }
        val open = SweptDiscGesturePoc.Eraser(listOf(PointD(-5.0, 0.0), PointD(0.0, 8.0), PointD(5.0, 0.0)), 0.25)
        assertFalse(assertIs<SweptDiscHitPoc.Complete>(dot.hitSwept(frame, open)).hit)
        val crossing = open.copy(points = listOf(PointD(-5.0, 0.0), PointD(5.0, 0.0)))
        assertTrue(assertIs<SweptDiscHitPoc.Complete>(dot.hitSwept(frame, crossing)).hit)
    }

    @Test fun rasterAndHitAgreeAtPixelCentersAcrossReflectedPressureBridge() {
        val seam = SweptDiscGeometryPoc.SEGMENT_EDGES
        val xs = DoubleArray(seam + 2) { if (it <= seam) it.toDouble() / seam else 11.0 }
        val pressures = FloatArray(xs.size) { if (it <= seam) 0f else 1f }
        val reflected = catalog(xs, pressures, Affine2D(a = -1.0, b = .18, c = .35, d = 1.25, tx = 16.0, ty = 8.0))
        val grid = BrushTileGridPoc(PointD(0.0, 0.0), 24, 16, samplesPerAxis = 1)
        val tile = assertIs<BrushTileBuild.Ready>(reflected.renderSwept(frame, grid, maxEdgeTests = 30_000_000)).tile
        var painted = 0
        for (y in 0 until grid.height) for (x in 0 until grid.width) {
            val coverage = tile.coverageBits(x, y) != 0
            val hit = assertIs<SweptDiscHitPoc.Complete>(reflected.hitSwept(frame, eraser(x + .5, y + .5, 1e-8)))
            assertEquals(coverage, hit.hit, "pixel $x, $y")
            if (hit.hit) painted++
        }
        assertTrue(painted in 1 until grid.width * grid.height)
        println("C1 pressure hit: pixel centers=${grid.width * grid.height} painted=$painted")
    }

    @Test fun longStrokeQueriesOnlyVisibleChunksAndRejectsExactWorkAndByteShortfalls() {
        val count = 100_000
        val long = catalog(DoubleArray(count) { it.toDouble() }, FloatArray(count))
        val gesture = eraser(50_010.0, 2.25)
        val result = assertIs<SweptDiscHitPoc.Complete>(long.hitSwept(frame, gesture))
        assertFalse(result.hit)
        assertTrue(result.candidateChunks in 1..2)
        assertTrue(long.chunkCount > 700)
        assertEquals(result, long.hitSwept(frame, gesture, maxWork = result.chargedWork))
        assertEquals(SweptDiscHitPoc.Rejected("hit-work-budget"), long.hitSwept(frame, gesture, maxWork = result.chargedWork - 1))
        val geometry = assertIs<SweptDiscBuild.Ready>(SweptDiscGeometryPoc.buildSegment(
            StrokeSamples.copyOf(DoubleArray(129) { it.toDouble() }, DoubleArray(129), FloatArray(129), LongArray(129)),
            0, BrushSpec(BrushKind.PRESSURE, 1, 8.0, -1))).geometry
        val bytes = geometry.logicalByteCharge + result.candidateChunks * 4
        assertEquals(result, long.hitSwept(frame, gesture, maxWorkingBytes = bytes))
        assertEquals(SweptDiscHitPoc.Rejected("hit-working-budget"), long.hitSwept(frame, gesture, maxWorkingBytes = bytes - 1))
        assertEquals(SweptDiscHitPoc.Rejected("content-frame-mismatch"), long.hitSwept(frame.copy(sceneRevision = 8), gesture))
        assertEquals(SweptDiscHitPoc.Rejected("invalid-gesture"), long.hitSwept(frame, eraser(0.0, 0.0, Double.NaN)))
        println("C1 pressure hit: long samples=$count chunks=${long.chunkCount} candidates=${result.candidateChunks} work=${result.chargedWork} bytes=$bytes")
    }
}
