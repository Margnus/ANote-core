package dev.notecore.canvas.prototype

import kotlin.test.*

class SweptDiscTileUnionTest {
    private val frame = FrameToken(SceneId("swept-page"), 7, 1, 1, 1, 1)
    private val grid = BrushTileGridPoc(PointD(0.0, 8.0), 32, 16, samplesPerAxis = 4)

    private fun retrace(transform: Affine2D = Affine2D()): ChunkedBrushPoc {
        val edges = SweptDiscGeometryPoc.SEGMENT_EDGES
        val xs = DoubleArray(edges * 2 + 1) { 4.0 + minOf(it, edges * 2 - it) * 0.125 }
        val samples = StrokeSamples.copyOf(xs, DoubleArray(xs.size) { 16.0 },
            FloatArray(xs.size) { 1f }, LongArray(xs.size) { it.toLong() })
        val stroke = StrokeObject(ObjectId("marker"), 1, LayerId("ink"),
            BrushSpec(BrushKind.HIGHLIGHTER, 1, 8.0, -1), samples, transform)
        return assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, stroke)).catalog
    }

    @Test fun retracedSegmentsShareSingleAlphaAndAdjacentTilesMatchWideTile() {
        val catalog = retrace()
        val wide = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, grid))
        assertEquals(2, wide.builtChunks)
        assertEquals(127, wide.tile.alphaByte(16, 8))
        assertEquals(127, wide.tile.alphaByte(20, 8)) // Segment endpoint.
        assertEquals(0, wide.tile.alphaByte(24, 8))
        assertEquals("swept-disc-subpixel-union-draft-1", wide.tile.ruleId)
        for (left in listOf(0, 16)) {
            val half = grid.copy(origin = PointD(left.toDouble(), 8.0), width = 16)
            val tile = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, half)).tile
            for (y in 0 until grid.height) for (x in 0 until half.width)
                assertEquals(wide.tile.coverageBits(x + left, y), tile.coverageBits(x, y), "x=${x + left} y=$y")
        }
    }

    @Test fun rotatedAndShearedStrokesHaveNoHorizontalOrVerticalTileSeam() {
        val center = PointD(16.0, 16.0)
        val wide = BrushTileGridPoc(PointD(8.0, 8.0), 32, 32, pixelSize = 0.5, samplesPerAxis = 2)
        for (linear in listOf(
            Affine2D(a = 0.8, b = 0.6, c = -0.6, d = 0.8),
            Affine2D(a = -0.9, b = 0.5, c = 0.35, d = 1.2),
        )) {
            val anchor = linear.map(center)
            val catalog = retrace(linear.copy(tx = center.x - anchor.x, ty = center.y - anchor.y))
            val original = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, wide))
            val full = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, wide, projectSegment = true))
            val constrained = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, wide,
                projectSegment = true, maxWorkingBytes = original.peakWorkingLogicalBytes))
            assertEquals(original.edgeTests, full.edgeTests)
            assertEquals(original.edgeTests, constrained.edgeTests)
            assertTrue(full.peakWorkingLogicalBytes > original.peakWorkingLogicalBytes)
            assertEquals(original.peakWorkingLogicalBytes, constrained.peakWorkingLogicalBytes)
            assertEquals(2, full.builtChunks)
            assertEquals(127, full.tile.alphaByte(16, 16))
            var partialPixels = 0
            for (top in listOf(0, 16)) for (left in listOf(0, 16)) {
                val subgrid = wide.copy(
                    origin = PointD(wide.origin.x + left * wide.pixelSize, wide.origin.y + top * wide.pixelSize),
                    width = 16, height = 16)
                val tile = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, subgrid)).tile
                for (y in 0 until 16) for (x in 0 until 16) {
                    val expected = full.tile.coverageBits(x + left, y + top)
                    assertEquals(expected, constrained.tile.coverageBits(x + left, y + top))
                    assertEquals(expected, tile.coverageBits(x, y), "$linear x=${x + left} y=${y + top}")
                    if (expected in 1..14) partialPixels++
                }
            }
            assertTrue(partialPixels > 0)
        }
    }

    @Test fun rowCrossingsPreserveTransformedCoverageAndUseReservedScratch() {
        val reflected = Affine2D(a = -0.9, b = 0.5, c = 0.35, d = 1.2)
        val catalog = retrace(reflected.copy(tx = 18.0, ty = -9.0))
        for (samples in listOf(1, 2, 4)) {
            val tileGrid = grid.copy(origin = PointD(-2.5, 8.75), pixelSize = 0.6, samplesPerAxis = samples)
            val reference = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tileGrid))
            val row = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tileGrid, reuseCrossingRows = true))
            val chain = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tileGrid,
                reuseCrossingRows = true, sweepMonotoneRows = true))
            val tight = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tileGrid, reuseCrossingRows = true,
                sweepMonotoneRows = true, maxWorkingBytes = reference.peakWorkingLogicalBytes))
            assertEquals(reference.edgeTests, tight.edgeTests)
            assertTrue(row.peakWorkingLogicalBytes > reference.peakWorkingLogicalBytes)
            assertTrue(row.edgeTests < reference.edgeTests)
            assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tileGrid, reuseCrossingRows = true,
                maxEdgeTests = row.edgeTests, maxWorkingBytes = row.peakWorkingLogicalBytes))
            assertEquals(BrushTileBuild.Rejected("raster-work-budget"),
                catalog.renderSwept(frame, tileGrid, reuseCrossingRows = true, maxEdgeTests = row.edgeTests - 1))
            for (y in 0 until tileGrid.height) for (x in 0 until tileGrid.width) {
                val bits = reference.tile.coverageBits(x, y)
                assertEquals(bits, row.tile.coverageBits(x, y))
                assertEquals(bits, chain.tile.coverageBits(x, y))
                assertEquals(bits, tight.tile.coverageBits(x, y))
                if (bits != 0) {
                    val bounds = row.tile.coverageRectangle
                    assertTrue(x in bounds.left until bounds.right && y in bounds.top until bounds.bottom)
                }
            }
        }
    }

    @Test fun cumulativeLimitsRejectWholeResultEvenWhenEachSegmentFits() {
        val catalog = retrace()
        val full = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, grid))
        assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, grid, maxEdgeTests = full.edgeTests,
            maxGeneratedVertices = full.generatedVertices, maxWorkingBytes = full.peakWorkingLogicalBytes))
        assertEquals(BrushTileBuild.Rejected("generated-vertex-budget"),
            catalog.renderSwept(frame, grid, maxGeneratedVertices = full.generatedVertices - 1))
        assertEquals(BrushTileBuild.Rejected("raster-work-budget"),
            catalog.renderSwept(frame, grid, maxEdgeTests = full.edgeTests - 1))
        assertEquals(BrushTileBuild.Rejected("working-budget"),
            catalog.renderSwept(frame, grid, maxWorkingBytes = full.peakWorkingLogicalBytes - 1))
        assertEquals(BrushTileBuild.Rejected("candidate-budget"), catalog.renderSwept(frame, grid, maxCandidateChunks = 1))
        assertEquals(BrushTileBuild.Cancelled, catalog.renderSwept(frame, grid, cancelled = { true }))
        println("Swept union: candidates=${full.candidateChunks} vertices=${full.generatedVertices} edgeTests=${full.edgeTests} peakLogicalBytes=${full.peakWorkingLogicalBytes}")
    }

    @Test fun varyingPressureMatchesAnalyticCoverageAwayFromTheEdgeAcrossBothPartitions() {
        val seam = SweptDiscGeometryPoc.SEGMENT_EDGES
        val size = seam * 2 + 1
        val samples = StrokeSamples.copyOf(
            DoubleArray(size) { (it - seam) * .18 },
            DoubleArray(size) { kotlin.math.abs(it - seam) * .06 },
            FloatArray(size) { if (it <= seam) (it % 17) / 32f else 1f - (it % 19) / 32f },
            LongArray(size) { it.toLong() })
        val brush = BrushSpec(BrushKind.PRESSURE, 1, 8.0, -1)
        val wide = BrushTileGridPoc(PointD(0.0, 0.0), 64, 32, samplesPerAxis = 2)
        val tileWidth = StagedBrushPagePoc.TILE
        var checked = 0
        var edgeDeficits = 0
        for (transform in listOf(Affine2D(tx = 32.0, ty = 16.0),
            Affine2D(a = -1.0, b = .18, c = .35, d = 1.25, tx = 32.0, ty = 16.0))) {
            val stroke = StrokeObject(ObjectId("pressure-seam"), 1, LayerId("ink"), brush, samples, transform)
            val catalog = assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, stroke)).catalog
            val oracle = assertIs<BrushEnvelopeBuild.Ready>(BrushEnvelopePoc.build(samples, brush, transform)).envelope
            // These transforms have inverse operator norm below 2. Reducing even the
            // minimum local radius by 0.25 moves the interior clear of the 0.125 px error band.
            val inverse = assertNotNull(transform.inverseOrNull())
            assertTrue(inverse.a * inverse.a + inverse.b * inverse.b + inverse.c * inverse.c + inverse.d * inverse.d < 4.0)
            val interior = assertIs<BrushEnvelopeBuild.Ready>(
                BrushEnvelopePoc.build(samples, brush.copy(width = 6.0), transform)).envelope
            val cold = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, wide)).tile
            for (left in 0 until wide.width step tileWidth) {
                val grid = wide.copy(origin = PointD(left.toDouble(), 0.0), width = tileWidth)
                val staged = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, grid, projectSegment = true,
                    reuseCrossingRows = true, sweepMonotoneRows = true, pressureSpans = true)).tile
                for (y in 0 until grid.height) for (x in 0 until grid.width) {
                    val bits = staged.coverageBits(x, y)
                    assertEquals(cold.coverageBits(left + x, y), bits, "$transform x=${left + x} y=$y")
                    for (sy in 0..1) for (sx in 0..1) {
                        val point = PointD(left + x + (sx + .5) / 2, y + (sy + .5) / 2)
                        val visible = bits and (1 shl (sy * 2 + sx)) != 0
                        if (visible) assertTrue(oracle.containsScene(point), "Overdraw at $point under $transform")
                        if (!visible && oracle.containsScene(point)) {
                            assertFalse(interior.containsScene(point), "Interior coverage missing at $point under $transform")
                            edgeDeficits++
                        }
                        checked++
                    }
                }
            }
        }
        assertTrue(edgeDeficits > 0)
        println("C1 pressure AA: analytic probes=$checked conservative edge deficits=$edgeDeficits")
    }

    @Test fun thinPressureStrokeBetweenPixelCentersRemainsVisibleWithExactSpans() {
        val samples = StrokeSamples.copyOf(doubleArrayOf(8.0, 56.0), doubleArrayOf(8.25, 8.25),
            floatArrayOf(0f, 0f), longArrayOf(0L, 1L))
        val brush = BrushSpec(BrushKind.PRESSURE, 1, 1.5, -1)
        val stroke = StrokeObject(ObjectId("thin-pressure"), 1, LayerId("ink"), brush, samples)
        val catalog = assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, stroke)).catalog
        val viewport = BrushTileGridPoc(PointD(0.0, 0.0), 64, 16, samplesPerAxis = 2)
        val exact = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, viewport)).tile
        val spans = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, viewport,
            reuseCrossingRows = true, sweepMonotoneRows = true, pressureSpans = true)).tile
        val centers = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, viewport.copy(samplesPerAxis = 1))).tile
        val oracle = assertIs<BrushEnvelopeBuild.Ready>(BrushEnvelopePoc.build(samples, brush, stroke.transform)).envelope
        for (x in 8 until 56) {
            assertTrue(oracle.containsScene(PointD(x + .25, 8.25)))
            assertEquals(3, exact.coverageBits(x, 8))
            assertEquals(exact.coverageBits(x, 8), spans.coverageBits(x, 8))
            assertEquals(0, centers.coverageBits(x, 8))
        }
    }
}
