package dev.notecore.canvas.prototype

import kotlin.test.*

class SweptDiscHitPocTest {
    private val frame = FrameToken(SceneId("pressure-hits"), 7, 1, 1, 1, 1)
    private val layer = LayerId("ink")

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

    @Test fun pageHitUsesFixedScenePrecisionAcrossViewportChangesAndRejectsStaleIdentity() {
        val dot = pressureStroke("point", 0.0)
        val scene = SceneSnapshot.restored(frame.sceneId, frame.sceneRevision, listOf(dot))
        val page = assertIs<SweptDiscPageBuildPoc.Ready>(SweptDiscPageHitPoc.build(scene, frame.sessionGeneration, layer)).page
        // Between the inscribed 16-sided chord and the true full-pressure disc.
        val angle = kotlin.math.PI / 16
        val gesture = eraser(3.97 * kotlin.math.cos(angle), 3.97 * kotlin.math.sin(angle), 1e-6)
        val catalog = assertIs<ChunkedBrushBuild.Ready>(ChunkedBrushPoc.build(frame, dot)).catalog
        assertFalse(assertIs<SweptDiscHitPoc.Complete>(catalog.hitSwept(frame, gesture, pixelSize = 16.0)).hit)
        val expected = assertIs<SweptDiscPageQueryPoc.Ready>(page.query(scene, frame, gesture))
        assertEquals(listOf(dot.id), expected.ids)
        val afterZoom = frame.copy(viewportVersion = 8, requestSequence = 11)
        assertEquals(expected, page.query(scene, afterZoom, gesture))
        val sameStamp = SceneSnapshot.restored(scene.id, scene.revision, listOf(dot))
        assertEquals(SweptDiscPageQueryPoc.Rejected("stale-content"), page.query(sameStamp, frame, gesture))
        assertEquals(SweptDiscPageQueryPoc.Rejected("stale-content"), page.query(scene, frame.copy(sessionGeneration = 2), gesture))
    }

    @Test fun pageBudgetRejectsTheWholeGestureAfterAnEarlierObjectHit() {
        val first = pressureStroke("z-first", 0.0)
        val second = pressureStroke("a-second", 12.0)
        val otherLayer = first.copy(id = ObjectId("other"), layerId = LayerId("other"))
        val scene = SceneSnapshot.restored(frame.sceneId, frame.sceneRevision, listOf(first, otherLayer, second))
        val page = assertIs<SweptDiscPageBuildPoc.Ready>(SweptDiscPageHitPoc.build(scene, frame.sessionGeneration, layer)).page
        val gesture = rectangle(-5.0, -5.0, 17.0, 5.0)
        val base = SweptDiscPageHitBudgetPoc()
        val complete = assertIs<SweptDiscPageQueryPoc.Ready>(page.query(scene, frame, gesture, base))
        assertEquals(listOf(first.id, second.id), complete.ids)
        assertEquals(2, complete.candidates)
        assertEquals(2, complete.catalogSamples)
        val geometry = assertIs<SweptDiscBuild.Ready>(
            SweptDiscGeometryPoc.build(first.samples, first.brush, Affine2D(a = 8.0, d = 8.0))).geometry
        val bytes = 2 * 8L + 16L + 72L + 4L + geometry.logicalByteCharge
        assertEquals(complete, page.query(scene, frame, gesture, base.copy(catalogSamples = 2, hits = 2,
            work = complete.chargedWork, candidates = 2, workingBytes = bytes)))
        for (budget in listOf(base.copy(catalogSamples = 1), base.copy(hits = 1), base.copy(work = complete.chargedWork - 1),
            base.copy(candidates = 1), base.copy(workingBytes = bytes - 1), base.copy(indexNodeTests = 0))) {
            assertIs<SweptDiscPageQueryPoc.Rejected>(page.query(scene, frame, gesture, budget))
        }
        assertSame(first, scene.find(first.id))
        assertSame(second, scene.find(second.id))
        assertEquals(complete, page.query(scene, frame, gesture))
        println("C1 pressure page: exact work=${complete.chargedWork} bytes=$bytes orderedHits=${complete.ids.size}")
    }

    @Test fun denseMixedPagePrunesTheGestureWithoutRebuildingEveryStroke() {
        val strokeCount = 10_000
        val objects = buildList {
            repeat(strokeCount) { i ->
                val stroke = pressureStroke("stroke-$i", (i % 100) * 30.0, (i / 100) * 20.0, 100)
                add(stroke)
                if (i % 100 == 0) add(TestArtwork(ObjectId("art-$i"), layer))
            }
        }
        val scene = SceneSnapshot.restoredObjects(frame.sceneId, frame.sceneRevision, objects)
        assertEquals(SweptDiscPageBuildPoc.Rejected("page-hit-source-budget"),
            SweptDiscPageHitPoc.build(scene, frame.sessionGeneration, layer, 999_999))
        val page = assertIs<SweptDiscPageBuildPoc.Ready>(SweptDiscPageHitPoc.build(scene, frame.sessionGeneration, layer, 1_000_000)).page
        val path = SweptDiscGesturePoc.Eraser(listOf(PointD(2.0, 0.0), PointD(65.0, 0.0)), 0.5)
        val hit = assertIs<SweptDiscPageQueryPoc.Ready>(page.query(scene, frame, path))
        val selected = assertIs<SweptDiscPageQueryPoc.Ready>(page.query(scene, frame, rectangle(2.0, -.5, 65.0, .5)))
        assertEquals(listOf("stroke-0", "stroke-1", "stroke-2"), hit.ids.map { it.value })
        assertEquals(hit.ids, selected.ids)
        assertEquals(3, hit.candidates)
        assertEquals(300, hit.catalogSamples)
        assertEquals(hit.catalogSamples, selected.catalogSamples)
        assertEquals(10_100, scene.objectCount)
        println("C1 pressure page: strokes=$strokeCount mixed=100 indexedSamples=1000000 candidates=${hit.candidates} catalogSamples=${hit.catalogSamples}")
    }

    @Test fun warmIndexMatchesColdAcrossDenseMoveDeleteUndoAndCurrentOrder() {
        val count = 10_000
        val strokes = List(count) { i -> pressureStroke("s-$i", (i % 100) * 30.0, (i / 100) * 20.0, 100) }
        val original = strokes.toMutableList<SceneObject>().also { it.add(1, TestArtwork(ObjectId("art"), layer)) }
        fun root(revision: Long, objects: List<SceneObject>) = SceneSnapshot.restoredObjects(frame.sceneId, revision, objects)
        val first = root(1, original)
        val moved = strokes[1].copy(objectRevision = 2, transform = Affine2D(tx = 30.0, ty = 10.0))
        val movedObjects = original.map { if (it.id == moved.id) moved else it }
        val second = root(2, movedObjects)
        val third = root(3, movedObjects.filterNot { it.id == moved.id })
        // Undo can restore a member before an earlier stable handle. Results follow canonical order.
        val restored = root(4, listOf(moved) + movedObjects.filterNot { it.id == moved.id })
        val query = ControlledMixedStrokeHits()
        val box = rectangle(-5.0, -5.0, 35.0, 15.0).points
        val costs = mutableListOf<Int>()
        val overlays = mutableListOf<Int>()
        for (scene in listOf(first, second, third, restored)) {
            val actual = query.query(scene, layer, box, null)
            val cached = assertNotNull(query.indexedPage)
            assertEquals(ControlledMixedStrokeHits().query(scene, layer, box, null), actual)
            assertEquals(actual, query.query(scene, layer, box, null))
            assertSame(cached, query.indexedPage)
            costs.add(cached.boundsSamplesVisited)
            overlays.add(cached.overlayCount)
        }
        assertEquals(listOf(1_000_000, 100, 0, 100), costs)
        assertEquals(listOf(0, 1, 1, 2), overlays)
        assertEquals(listOf(moved.id, strokes[0].id), query.query(restored, layer, box, null).ids)
        val sameStamp = root(4, movedObjects)
        assertEquals(listOf(strokes[0].id, moved.id), query.query(sameStamp, layer, box, null).ids)
        assertEquals(1_000_000, query.indexedPage?.boundsSamplesVisited)
        println("C1 pressure warm: bounds samples=$costs overlays=$overlays sameRevisionReuse=true")
    }

    @Test fun largeEditRepacksAndSameStampReplacementIsNeverMistakenForTheCachedRoot() {
        val strokes = List(257) { i -> pressureStroke("s-$i", i * 20.0) }
        val original = SceneSnapshot.restored(frame.sceneId, 1, strokes)
        val moved = SceneSnapshot.restored(frame.sceneId, 2, strokes.map { it.copy(transform = it.transform.copy(ty = 40.0)) })
        val query = ControlledMixedStrokeHits()
        val box = rectangle(-5.0, -5.0, 5.0, 5.0).points
        assertEquals(listOf(strokes[0].id), query.query(original, layer, box, null).ids)
        assertTrue(query.query(moved, layer, box, null).ids.isEmpty())
        assertEquals(257, query.indexedPage?.boundsSamplesVisited)
        assertEquals(0, query.indexedPage?.overlayCount)
        val repacked = query.indexedPage
        assertEquals(listOf(strokes[0].id), query.query(SceneSnapshot.restored(frame.sceneId, 2, strokes), layer, box, null).ids)
        assertNotSame(repacked, query.indexedPage)
    }

    private fun pressureStroke(id: String, x: Double, y: Double = 0.0, count: Int = 1) =
        StrokeObject(ObjectId(id), 1, layer, BrushSpec(BrushKind.PRESSURE, 1, 8.0, -1),
            StrokeSamples.copyOf(DoubleArray(count) { it / 10.0 }, DoubleArray(count),
                FloatArray(count) { if (count == 1 || it % 3 == 0) 1f else 0f }, LongArray(count) { it.toLong() }),
            Affine2D(tx = x, ty = y))

    private class TestArtwork(override val id: ObjectId, override val layerId: LayerId) : SceneObject {
        override val objectRevision = 1L
        override val transform = Affine2D()
        override fun bounds() = BoundsD(0.0, -5.0, 100.0, 5.0)
    }
}
