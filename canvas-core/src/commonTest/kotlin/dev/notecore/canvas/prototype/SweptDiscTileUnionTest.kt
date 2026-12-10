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

    @Test fun adaptiveDiscsKeepThinCoverageAndExpandOnlyTheThickCenterSample() {
        val grid = BrushTileGridPoc(PointD(0.0, 0.0), 16, 16, samplesPerAxis = 2)
        fun raster(pressure: Float, target: BrushTileGridPoc, adaptive: Boolean,
            transform: Affine2D = Affine2D(), withBridge: Boolean = false): BrushTileBuild.Ready {
            val samples = if (withBridge) StrokeSamples.copyOf(doubleArrayOf(3.25, 11.25),
                doubleArrayOf(8.25, 8.25), floatArrayOf(pressure, pressure), longArrayOf(0, 1))
            else StrokeSamples.copyOf(doubleArrayOf(8.25), doubleArrayOf(8.25), floatArrayOf(pressure), longArrayOf(0))
            val stroke = StrokeObject(ObjectId("adaptive-disc"), 1, LayerId("ink"),
                BrushSpec(BrushKind.PRESSURE, 1, 4.0, -1), samples, transform)
            val catalog = assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, stroke)).catalog
            return assertIs(catalog.renderSwept(frame, target, reuseCrossingRows = true,
                sweepMonotoneRows = true, pressureSpans = true, adaptivePressureDiscs = adaptive))
        }
        val thin = raster(0f, grid, adaptive = false).tile
        val adaptiveThin = raster(0f, grid, adaptive = true).tile
        val thick = raster(1f, grid, adaptive = false)
        val adaptiveThick = raster(1f, grid, adaptive = true)
        val center = raster(1f, grid.copy(samplesPerAxis = 1), adaptive = false).tile
        val shear = Affine2D(c = .2)
        val affine = raster(1f, grid, adaptive = false, transform = shear).tile
        val adaptiveAffine = raster(1f, grid, adaptive = true, transform = shear).tile
        val thinBridge = raster(0f, grid, adaptive = false, withBridge = true).tile
        val adaptiveThinBridge = raster(0f, grid, adaptive = true, withBridge = true).tile
        val centerBridge = raster(1f, grid.copy(samplesPerAxis = 1), adaptive = false, withBridge = true).tile
        val adaptiveThickBridge = raster(1f, grid, adaptive = true, withBridge = true).tile
        val overlap = StrokeObject(ObjectId("adaptive-overlap"), 1, LayerId("ink"),
            BrushSpec(BrushKind.PRESSURE, 1, 4.0, -1),
            StrokeSamples.copyOf(doubleArrayOf(8.25, 8.25), doubleArrayOf(8.25, 8.25),
                floatArrayOf(0f, 1f), longArrayOf(0, 1)))
        val overlapCatalog = assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, overlap)).catalog
        val adaptiveOverlap = assertIs<BrushTileBuild.Ready>(overlapCatalog.renderSwept(frame, grid,
            reuseCrossingRows = true, sweepMonotoneRows = true, pressureSpans = true, adaptivePressureDiscs = true)).tile
        assertTrue(adaptiveThick.edgeTests < thick.edgeTests)
        assertTrue(thin.coverageBits(8, 8) in 1..14)
        for (y in 0 until grid.height) for (x in 0 until grid.width) {
            assertEquals(thin.coverageBits(x, y), adaptiveThin.coverageBits(x, y))
            assertEquals(15 * center.coverageBits(x, y), adaptiveThick.tile.coverageBits(x, y))
            assertEquals(affine.coverageBits(x, y), adaptiveAffine.coverageBits(x, y))
            assertEquals(thinBridge.coverageBits(x, y), adaptiveThinBridge.coverageBits(x, y))
            assertEquals(15 * centerBridge.coverageBits(x, y), adaptiveThickBridge.coverageBits(x, y))
            assertEquals(thin.coverageBits(x, y) or (15 * center.coverageBits(x, y)), adaptiveOverlap.coverageBits(x, y))
        }
    }

    @Test fun affinePressureFallbackMatchesMixedColdCoverageAndCanonicalHits() {
        val thinSamples = StrokeSamples.copyOf(DoubleArray(145) { (it - 72) * .25 },
            DoubleArray(145) { (it % 11 - 5) * .0625 },
            FloatArray(145) { if (it < 48) 0f else (it % 13) / 16f }, LongArray(145) { it.toLong() })
        val thick = StrokeObject(ObjectId("thick"), 1, LayerId("ink"),
            BrushSpec(BrushKind.PRESSURE, 1, 9.0, 0x8044cc33.toInt()),
            StrokeSamples.copyOf(doubleArrayOf(4.125, 48.125), doubleArrayOf(12.5, 42.75),
                floatArrayOf(1f, 1f), longArrayOf(0, 1)))
        val transforms = listOf(
            Affine2D(a = -1.0, b = .1875, c = .375, d = .375, tx = 28.375, ty = 22.625),
            Affine2D(a = .75, b = .75, c = -.25, d = .25, tx = 28.375, ty = 22.625),
            Affine2D(a = 1.0, b = .125, c = .75, d = .375, tx = 28.375, ty = 22.625),
        )
        var compared = 0L
        val layer = thick.layerId
        for (transform in transforms) {
            val thin = StrokeObject(ObjectId("thin"), 1, layer,
                BrushSpec(BrushKind.PRESSURE, 1, 8.0, 0xaaee22bb.toInt()), thinSamples, transform)
            val scene = SceneSnapshot.restored(frame.sceneId, frame.sceneRevision, listOf(thick, thin))
            val hitTester = ControlledMixedStrokeHits()
            val center = transform.map(PointD(thinSamples.x(128), thinSamples.y(128)))
            val away = transform.map(PointD(thinSamples.x(128), thinSamples.y(128) - 20.0))
            for (pixelSize in listOf(.75, 1.0, 1.25)) {
                val target = BrushFrameGridPoc(PointD(-.375, -.125), 97, 81, pixelSize, samplesPerAxis = 1)
                val stage = StagedBrushPagePoc(scene, frame, layer, target, 2L * 1024 * 1024, 10_000_000L,
                    pressureSpans = true, preserveThinPressure = true)
                var step: StagedBrushPagePoc.Step
                do { step = stage.advance { false } } while (step.more)
                val actual = assertNotNull(step.pixels, step.failure)
                val expected = BrushTilePixelsPoc.Companion.Composition(frame, layer, target, preserveThinPressure = true)
                val allCenters = BrushTilePixelsPoc.Companion.Composition(frame, layer, target)
                val allFull = BrushTilePixelsPoc.Companion.Composition(frame, layer, target.copy(samplesPerAxis = 2))
                fun draw(stroke: StrokeObject) {
                    val catalog = assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, stroke)).catalog
                    // Independent traversal with 17 px tiles; no mixed stage or page index.
                    for (y in 0 until target.height step 17) for (x in 0 until target.width step 17) {
                        val tile = BrushTileGridPoc(PointD(target.origin.x + x * pixelSize, target.origin.y + y * pixelSize),
                            minOf(17, target.width - x), minOf(17, target.height - y), pixelSize, samplesPerAxis = 2)
                        val full = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tile)).tile
                        val center = assertIs<BrushTileBuild.Ready>(catalog.renderSwept(frame, tile.copy(samplesPerAxis = 1))).tile
                        val rgb = stroke.brush.argb and 0xffffff
                        assertTrue(expected.over(if (stroke === thin) full else center, rgb, { false }, x, y))
                        assertTrue(allCenters.over(center, rgb, { false }, x, y))
                        assertTrue(allFull.over(full, rgb, { false }, x, y))
                    }
                }
                draw(thick); draw(thin)
                val reference = expected.finish()
                val allOne = allCenters.finish()
                val allTwo = allFull.finish()
                var differsFromOne = false
                var differsFromTwo = false
                repeat(reference.logicalBytes.toInt()) { index ->
                    val byte = actual.byteAt(index)
                    assertEquals(reference.byteAt(index), byte, "$transform step=$pixelSize byte=$index")
                    differsFromOne = differsFromOne || allOne.byteAt(index) != byte
                    differsFromTwo = differsFromTwo || allTwo.byteAt(index) != byte
                    compared++
                }
                assertTrue(differsFromOne && differsFromTwo)
                val hit = hitTester.query(scene, layer, listOf(center), eraserRadius = .0625)
                assertNull(hit.rejection)
                assertTrue(thin.id in hit.ids)
                val miss = hitTester.query(scene, layer, listOf(away), eraserRadius = .0625)
                assertNull(miss.rejection)
                assertFalse(thin.id in miss.ids)
            }
        }
        println("C1 affine pressure fallback: cases=9 rgbaBytes=$compared hitProbes=18")
    }
}
