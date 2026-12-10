package dev.notecore.canvas.prototype

import kotlin.math.*

/** Primitive signatures avoid Function1<Int, Double> boxing in the ART per-edge hot loop.
 * Both plans remain immutable; no extra geometry or samples are copied/retained.
 */
private interface RasterContourPath {
    val contourCount: Int
    fun start(contour: Int): Int
    fun end(contour: Int): Int
    fun x(vertex: Int): Double
    fun y(vertex: Int): Double
}

private class ProjectedRasterContourPath(
    private val plan: BrushPathPlan, private val positions: DoubleArray,
) : RasterContourPath {
    override val contourCount get() = plan.contourCount
    override fun start(contour: Int) = plan.contourStart(contour)
    override fun end(contour: Int) = plan.contourEnd(contour)
    override fun x(vertex: Int) = positions[vertex * 2]
    override fun y(vertex: Int) = positions[vertex * 2 + 1]
}

internal sealed interface BrushPixelGridPoc {
    val origin: PointD
    val width: Int
    val height: Int
    val pixelSize: Double
    val samplesPerAxis: Int
    val bounds: BoundsD get() = BoundsD(origin.x, origin.y, origin.x + width * pixelSize, origin.y + height * pixelSize)
}

/** Complete output geometry. Raster work still uses the bounded tile type below. */
internal data class BrushFrameGridPoc(override val origin: PointD, override val width: Int, override val height: Int,
    override val pixelSize: Double = 1.0, override val samplesPerAxis: Int = 2,
) : BrushPixelGridPoc {
    init {
        require(width in 1..4096 && height in 1..4096 && width.toLong() * height <= 8388608)
        require(pixelSize.isFinite() && pixelSize in 0.0001..1e6 && samplesPerAxis in listOf(1, 2, 4))
        require(abs(origin.x) <= 1e9 && abs(origin.y) <= 1e9)
        require(abs(origin.x + ((width - 1) / 128) * 128 * pixelSize) <= 1e9)
        require(abs(origin.y + ((height - 1) / 128) * 128 * pixelSize) <= 1e9)
    }
}

internal data class BrushTileGridPoc(override val origin: PointD, override val width: Int, override val height: Int,
    override val pixelSize: Double = 1.0, override val samplesPerAxis: Int = 2,
) : BrushPixelGridPoc {
    init {
        require(width in 1..128 && height in 1..128 && width * height <= 16384)
        require(pixelSize.isFinite() && pixelSize in 0.0001..1e6 && samplesPerAxis in listOf(1, 2, 4))
        require(abs(origin.x) <= 1e9 && abs(origin.y) <= 1e9)
    }
}

internal sealed interface ChunkedBrushBuild {
    data class Ready(val catalog: ChunkedBrushPoc) : ChunkedBrushBuild
    data class Rejected(val reason: String) : ChunkedBrushBuild
    data object Cancelled : ChunkedBrushBuild
}

internal sealed interface BrushTileBuild {
    data class Ready(val tile: BrushTileMaskPoc, val candidateChunks: Int, val builtChunks: Int,
        val generatedVertices: Long, val edgeTests: Long, val peakWorkingLogicalBytes: Long,
        val contourVertexTests: Long = 0) : BrushTileBuild
    data class Rejected(val reason: String) : BrushTileBuild
    data object Cancelled : BrushTileBuild
}

internal data class CoverageRectangle(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val channels: Long get() = (right - left) * (bottom - top) * 4L
}

/** Per-stroke subpixel union: immutable bits are resolved to opacity only AFTER every chunk.
 * A different stroke needs a different mask and normal canonical z-order compositing.
 */
internal class BrushTileMaskPoc internal constructor(
    val frame: FrameToken, val geometryKey: GeometryCacheKey, val ownerLayer: LayerId,
    val grid: BrushTileGridPoc, private val coverage: IntArray, val sourceAlpha: Double,
    val sceneTolerance: Double, val segmentsPerChunk: Int,
    val ruleId: String = "chunked-subpixel-union-draft-1",
    val coverageRectangle: CoverageRectangle = CoverageRectangle(0, 0, grid.width, grid.height),
) {
    val logicalBytes: Long get() = coverage.size * 4L
    fun coverageBits(x: Int, y: Int): Int { require(x in 0 until grid.width && y in 0 until grid.height); return coverage[y * grid.width + x] }
    fun alphaByte(x: Int, y: Int) = (coverageBits(x, y).countOneBits() * sourceAlpha * 255 / (grid.samplesPerAxis * grid.samplesPerAxis)).roundToInt()
    fun canPublish(gate: FramePublicationGate, expectedLayer: LayerId) = ownerLayer == expectedLayer && gate.canPublish(frame)
}

internal data class SweptMaskContentKey(
    val geometry: GeometryCacheKey,
    val sessionGeneration: Long,
    val ownerLayer: LayerId,
    val brush: BrushSpec,
    val transform: Affine2D,
    val samplesIdentity: Any,
)

/** Immutable per-stroke chunk bounds/index. Shared boundary sample covers every original edge.
 * Not a second Scene, a render planner, global cache or app rendering backend.
 */
internal class ChunkedBrushPoc private constructor(
    private val captured: FrameToken, private val stroke: StrokeObject, val segmentsPerChunk: Int,
    private val boxes: DoubleArray, private val index: PackedRTreePoc,
) {
    // Opaque derived-cache identity: keys must not retain the catalog/canonical sample arrays.
    internal val cacheIdentity = Any()
    internal val contentFrame: FrameToken get() = captured
    val ownerLayer: LayerId get() = stroke.layerId
    // Conservative per-job retention charge, even when several jobs share the same source.
    // Index object headers/references are excluded; catalog count is separately bounded by host.
    val inputPayloadBytes: Long get() = stroke.samples.size * 28L + boundsPayloadBytes
    val chunkCount: Int get() = boxes.size / 4
    val boundsPayloadBytes: Long get() = boxes.size * 8L
    val indexNodeCount: Int get() = index.nodeCount
    val geometryKey = GeometryCacheKey(captured.sceneId, stroke.id, stroke.objectRevision, stroke.brush.kind, stroke.brush.algorithmVersion)
    internal fun sweptMaskContentKey() = SweptMaskContentKey(geometryKey, captured.sessionGeneration,
        ownerLayer, stroke.brush, stroke.transform, stroke.samples.cacheIdentity)
    fun chunkStart(id: Int): Int { require(id in 0 until chunkCount); return id * segmentsPerChunk }
    fun chunkEnd(id: Int) = minOf(stroke.samples.size - 1, chunkStart(id) + segmentsPerChunk)
    fun chunkBounds(id: Int): BoundsD {
        require(id in 0 until chunkCount)
        return BoundsD(boxes[id * 4], boxes[id * 4 + 1], boxes[id * 4 + 2], boxes[id * 4 + 3])
    }
    fun queryChunks(bounds: BoundsD): SpatialQuery = index.query(bounds)

    /** Query is read-only. Budget refusal never becomes a miss or returns a partial selection. */
    fun hitSwept(frame: FrameToken, gesture: SweptDiscGesturePoc, pixelSize: Double = 1.0,
                 maxWork: Long = 4_000_000, maxWorkingBytes: Long = 1024 * 1024): SweptDiscHitPoc {
        require(maxWork > 0 && maxWorkingBytes in 0..64L * 1024 * 1024)
        fun reject(reason: String) = SweptDiscHitPoc.Rejected(reason)
        if (frame.sceneId != captured.sceneId || frame.sceneRevision != captured.sceneRevision) return reject("content-frame-mismatch")
        if (segmentsPerChunk != SweptDiscGeometryPoc.SEGMENT_EDGES) return reject("segment-layout")
        if (pixelSize !in 0.0001..1_000_000.0) return reject("pixel-size")
        if (gesture.points.size.toLong() > maxWork) return reject("hit-work-budget")
        val query = queryChunks(gesture.boundsOrNull() ?: return reject("invalid-gesture"))
        var work = gesture.points.size.toLong() + query.entryTests + query.nodeTests
        if (work > maxWork) return reject("hit-work-budget")
        val selectionBytes = query.ids.size * 4L
        if (selectionBytes > maxWorkingBytes) return reject("hit-working-budget")
        if (query.ids.isEmpty()) return SweptDiscHitPoc.Complete(false, work, 0)
        val t = stroke.transform
        val a = t.a / pixelSize; val b = t.b / pixelSize; val c = t.c / pixelSize; val d = t.d / pixelSize
        if (!a.isFinite() || !b.isFinite() || !c.isFinite() || !d.isFinite()) return reject("target-range")
        val pixelTransform = Affine2D(a, b, c, d)
        // Charge the full segment before checking any contour. The second gesture-edge pass
        // covers lasso containment; the constant covers geometry and projection scans.
        val workPerVertex = 2L * gesture.edgeCount + 8
        for (id in query.ids.sorted()) {
            val vertices = minOf(400_000L, (maxWork - work) / workPerVertex)
            if (vertices < 3) return reject("hit-work-budget")
            val budget = BrushGeometryBudget(maxVertices = vertices.toInt(), logicalBytes = maxWorkingBytes - selectionBytes)
            val geometry = when (val built = SweptDiscGeometryPoc.buildSegment(stroke.samples, id, stroke.brush, pixelTransform,
                budget = budget)) {
                is SweptDiscBuild.Ready -> built.geometry
                is SweptDiscBuild.Rejected -> return reject(when (built.reason) {
                    BrushGeometryRejection.VERTEX_CAPACITY -> "hit-work-budget"
                    BrushGeometryRejection.BYTE_CAPACITY -> "hit-working-budget"
                    else -> built.reason.name
                })
            }
            work += geometry.vertexCount * workPerVertex
            val plan = when (val prepared = BrushPathPlanner.prepare(geometry, t, BrushPathPrecision.FLOAT64)) {
                is BrushPathPlanResult.Ready -> prepared.plan
                is BrushPathPlanResult.Rejected -> return reject(prepared.reason.name)
            }
            if (plan.intersects(gesture)) return SweptDiscHitPoc.Complete(true, work, query.ids.size)
        }
        return SweptDiscHitPoc.Complete(false, work, query.ids.size)
    }

    fun render(frame: FrameToken, grid: BrushTileGridPoc, sceneTolerance: Double = 0.05,
        maxWorkingBytes: Long = 1024 * 1024, maxCandidateChunks: Int = 128, maxEdgeTests: Long = 20_000_000,
        cancelled: () -> Boolean = { false },
    ): BrushTileBuild {
        return renderUnion(frame, grid, sceneTolerance, maxWorkingBytes, maxCandidateChunks, maxEdgeTests,
            Long.MAX_VALUE, swept = false, cancelled = cancelled)
    }

    /** Unfrozen swept-disc consumer, also used by the Android staged-page preview candidate. */
    fun renderSwept(frame: FrameToken, grid: BrushTileGridPoc, maxTargetDeviation: Double = 0.125,
        maxWorkingBytes: Long = 1024 * 1024, maxCandidateChunks: Int = 128,
        maxEdgeTests: Long = 20_000_000, maxGeneratedVertices: Long = 400_000,
        projectSegment: Boolean = false, reuseCrossingRows: Boolean = false, sweepMonotoneRows: Boolean = false,
        pressureSpans: Boolean = false, adaptivePressureDiscs: Boolean = false, cancelled: () -> Boolean = { false },
    ): BrushTileBuild {
        if (segmentsPerChunk != SweptDiscGeometryPoc.SEGMENT_EDGES) return BrushTileBuild.Rejected("segment-layout")
        return renderUnion(frame, grid, maxTargetDeviation, maxWorkingBytes, maxCandidateChunks,
            maxEdgeTests, maxGeneratedVertices, swept = true, projectSegment = projectSegment, reuseCrossingRows = reuseCrossingRows,
            sweepMonotoneRows = sweepMonotoneRows, pressureSpans = pressureSpans,
            adaptivePressureDiscs = adaptivePressureDiscs, cancelled = cancelled)
    }

    private fun renderUnion(frame: FrameToken, grid: BrushTileGridPoc, sceneTolerance: Double,
        maxWorkingBytes: Long, maxCandidateChunks: Int, maxEdgeTests: Long, maxGeneratedVertices: Long,
        swept: Boolean, projectSegment: Boolean = false, reuseCrossingRows: Boolean = false,
        sweepMonotoneRows: Boolean = false, pressureSpans: Boolean = false,
        adaptivePressureDiscs: Boolean = false, cancelled: () -> Boolean,
    ): BrushTileBuild {
        require(maxWorkingBytes > 0 && maxCandidateChunks > 0 && maxEdgeTests > 0 && maxGeneratedVertices > 0)
        require(sceneTolerance.isFinite() && sceneTolerance in 0.0001..4.0)
        if (cancelled()) return BrushTileBuild.Cancelled
        if (frame.sceneId != captured.sceneId || frame.sceneRevision != captured.sceneRevision) return BrushTileBuild.Rejected("content-frame-mismatch")
        val candidates = queryChunks(grid.bounds).ids.sorted()
        if (candidates.size > maxCandidateChunks) return BrushTileBuild.Rejected("candidate-budget")
        val maskBytes = grid.width * grid.height * 4L
        val stableBytes = maskBytes + candidates.size * 4L
        if (stableBytes > maxWorkingBytes) return BrushTileBuild.Rejected("working-budget")
        val mask = IntArray(grid.width * grid.height)
        var vertices = 0L; var work = 0L; var peakWorking = stableBytes; var built = 0; var fullPixels = 0
        var contourVertexTests = 0L
        val ss = grid.samplesPerAxis; val full = (1 shl (ss * ss)) - 1
        val usePressureSpans = pressureSpans && ss == 2 && stroke.brush.kind == BrushKind.PRESSURE
        val alpha = if (swept) (BrushDisplayRules.displayArgb(stroke.brush) ushr 24) / 255.0
            else (stroke.brush.argb ushr 24) / 255.0 * if (stroke.brush.kind == BrushKind.HIGHLIGHTER) 0.25 else 1.0
        val t = stroke.transform
        // Keep the existing sampled edges for shear, rotation and unequal axis scales.
        val axisAlignedUniform = t.b == 0.0 && t.c == 0.0 && abs(t.a) == abs(t.d)
        val adaptiveThreshold = if (adaptivePressureDiscs && swept && ss == 2 &&
            stroke.brush.kind == BrushKind.PRESSURE && axisAlignedUniform)
            pressureWidthThreshold(stroke, grid.pixelSize) else Double.POSITIVE_INFINITY
        var coveredLeft = grid.width
        var coveredTop = grid.height
        var coveredRight = 0
        var coveredBottom = 0

        for (id in candidates) {
            if (fullPixels == mask.size) break // Union is complete at every subpixel; later chunks cannot change it.
            if (cancelled()) return BrushTileBuild.Cancelled
            val rasterPath: RasterContourPath
            var crossingEdges: IntArray? = null
            if (swept) {
                val available = maxWorkingBytes - stableBytes
                if (available <= 0) return BrushTileBuild.Rejected("working-budget")
                val remaining = maxGeneratedVertices - vertices
                if (remaining < 3) return BrushTileBuild.Rejected("generated-vertex-budget")
                val pixel = grid.pixelSize
                val pixelTransform = Affine2D(t.a / pixel, t.b / pixel, t.c / pixel, t.d / pixel)
                val budget = BrushGeometryBudget(maxVertices = minOf(400_000L, remaining).toInt(),
                    logicalBytes = minOf(available, 64L * 1024 * 1024))
                val geometry = when (val result = SweptDiscGeometryPoc.buildSegment(stroke.samples, id, stroke.brush,
                    pixelTransform, sceneTolerance, budget)) {
                    is SweptDiscBuild.Ready -> result.geometry
                    is SweptDiscBuild.Rejected -> return BrushTileBuild.Rejected(when (result.reason) {
                        BrushGeometryRejection.VERTEX_CAPACITY -> "generated-vertex-budget"
                        BrushGeometryRejection.BYTE_CAPACITY -> "working-budget"
                        else -> result.reason.name
                    })
                }
                val path = when (val result = BrushPathPlanner.prepare(geometry, t, BrushPathPrecision.FLOAT64)) {
                    is BrushPathPlanResult.Ready -> result.plan
                    is BrushPathPlanResult.Rejected -> return BrushTileBuild.Rejected(result.reason.name)
                }
                peakWorking = maxOf(peakWorking, stableBytes + geometry.logicalByteCharge)
                vertices += path.vertexCount
                // Retain transformed coordinates only for this segment. Tight callers can
                // still read the validated plan directly within their original budget.
                val projectionBytes = path.vertexCount * 16L
                rasterPath = if (projectSegment && projectionBytes <= available - geometry.logicalByteCharge) {
                    peakWorking = maxOf(peakWorking, stableBytes + geometry.logicalByteCharge + projectionBytes)
                    val positions = DoubleArray(path.vertexCount * 2)
                    for (vertex in 0 until path.vertexCount) {
                        if (vertex % 256 == 0 && cancelled()) return BrushTileBuild.Cancelled
                        positions[vertex * 2] = path.x(vertex)
                        positions[vertex * 2 + 1] = path.y(vertex)
                    }
                    ProjectedRasterContourPath(path, positions)
                } else object : RasterContourPath {
                    override val contourCount get() = path.contourCount
                    override fun start(contour: Int) = path.contourStart(contour)
                    override fun end(contour: Int) = path.contourEnd(contour)
                    override fun x(vertex: Int) = path.x(vertex)
                    override fun y(vertex: Int) = path.y(vertex)
                }
                val rowCapacity = minOf(64, path.vertexCount)
                val rowBytes = rowCapacity * 4L
                val projectedBytes = if (rasterPath is ProjectedRasterContourPath) projectionBytes else 0L
                val segmentBytes = stableBytes + geometry.logicalByteCharge + projectedBytes
                if (reuseCrossingRows && rowBytes <= maxWorkingBytes - segmentBytes) {
                    if (rowCapacity > maxEdgeTests - work) return BrushTileBuild.Rejected("raster-work-budget")
                    work += rowCapacity
                    crossingEdges = IntArray(rowCapacity)
                    peakWorking = maxOf(peakWorking, segmentBytes + rowBytes)
                }
            } else {
                val start = chunkStart(id); val end = chunkEnd(id); val count = end - start + 1
                // Caller input is already canonical/owned. Account both temporary projection copies.
                val projectionBytes = count * 56L
                val available = maxWorkingBytes - stableBytes - projectionBytes
                if (available <= 0) return BrushTileBuild.Rejected("working-budget")
                val xs = DoubleArray(count); val ys = DoubleArray(count)
                val pressure = FloatArray(count); val time = LongArray(count)
                repeat(count) { i ->
                    xs[i] = stroke.samples.x(start + i); ys[i] = stroke.samples.y(start + i)
                    pressure[i] = stroke.samples.pressure(start + i); time[i] = stroke.samples.timeMicros(start + i)
                }
                val input = StrokeSamples.copyOf(xs, ys, pressure, time)
                val produced = when (val result = ReducedBrushPathPoc.build(input, stroke.brush, stroke.transform,
                    sceneTolerance, maxWorkingBytes = available, cancelled = cancelled)) {
                    is ReducedBrushPathBuild.Ready -> result
                    is ReducedBrushPathBuild.Rejected -> return BrushTileBuild.Rejected(result.reason)
                    ReducedBrushPathBuild.Cancelled -> return BrushTileBuild.Cancelled
                }
                val path = produced.path
                peakWorking = maxOf(peakWorking, stableBytes + projectionBytes + produced.workingLogicalBytes)
                vertices += path.vertexCount
                rasterPath = object : RasterContourPath {
                    override val contourCount get() = path.contourCount
                    override fun start(contour: Int) = path.contourStart(contour)
                    override fun end(contour: Int) = path.contourEnd(contour)
                    override fun x(vertex: Int) = path.x(vertex)
                    override fun y(vertex: Int) = path.y(vertex)
                }
            }
            built++

            var sampleIndex = chunkStart(id) - 1
            for (contour in 0 until rasterPath.contourCount) {
                val first = rasterPath.start(contour); val last = rasterPath.end(contour)
                contourVertexTests += last - first
                // Each sample disc precedes its optional four-vertex bridge. The stroke still
                // blends once, including overlaps between center and full sampled contours.
                val centerOnly = if (adaptiveThreshold < 1.0) {
                    if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                    work++
                    if (last - first > 4) {
                        0.25 + 0.75 * stroke.samples.pressure(++sampleIndex) > adaptiveThreshold
                    } else {
                        thickPressureBridge(sampleIndex, adaptiveThreshold)
                    }
                } else false
                val samples = if (centerOnly) 1 else ss
                var left = Double.POSITIVE_INFINITY; var top = Double.POSITIVE_INFINITY
                var right = Double.NEGATIVE_INFINITY; var bottom = Double.NEGATIVE_INFINITY
                val checkMonotone = sweepMonotoneRows && crossingEdges != null && last - first <= crossingEdges.size
                var topVertex = first
                var previousY = if (checkMonotone) rasterPath.y(last - 1) else 0.0
                var firstDirection = 0
                var direction = 0
                var turns = 0
                for (i in first until last) {
                    if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                    if (work++ % 256 == 0L && cancelled()) return BrushTileBuild.Cancelled
                    val vx = rasterPath.x(i); val vy = rasterPath.y(i)
                    if (vy < top) { top = vy; topVertex = i }
                    left = minOf(left, vx); right = maxOf(right, vx); bottom = maxOf(bottom, vy)
                    if (checkMonotone && previousY != vy) {
                        val nextDirection = if (previousY < vy) 1 else -1
                        if (firstDirection == 0) firstDirection = nextDirection
                        else if (direction != nextDirection) turns++
                        direction = nextDirection
                    }
                    previousY = vy
                }
                if (direction != firstDirection) turns++
                val x0 = floor((left - grid.origin.x) / grid.pixelSize).coerceIn(0.0, grid.width.toDouble()).toInt()
                val x1 = floor((right - grid.origin.x) / grid.pixelSize).coerceIn(-1.0, grid.width - 1.0).toInt()
                val y0 = floor((top - grid.origin.y) / grid.pixelSize).coerceIn(0.0, grid.height.toDouble()).toInt()
                val y1 = floor((bottom - grid.origin.y) / grid.pixelSize).coerceIn(-1.0, grid.height - 1.0).toInt()
                if (x0 > x1 || y0 > y1) continue
                if (reuseCrossingRows) {
                    coveredLeft = minOf(coveredLeft, x0); coveredTop = minOf(coveredTop, y0)
                    coveredRight = maxOf(coveredRight, x1 + 1); coveredBottom = maxOf(coveredBottom, y1 + 1)
                }
                // Keep the exact original cross product. The shared row only filters edges
                // whose endpoints lie on the same side of py; it does not divide or round x.
                if (crossingEdges != null && last - first <= crossingEdges.size) {
                    // With exactly one ascent and one descent around the ring, both
                    // chains starting at the minimum Y advance monotonically with py.
                    val monotone = checkMonotone && turns == 2
                    var forward = topVertex
                    var backward = topVertex
                    for (y in y0..y1) for (sy in 0 until samples) {
                        if (cancelled()) return BrushTileBuild.Cancelled
                        val py = grid.origin.y + (y + (sy + 0.5) / samples) * grid.pixelSize
                        if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                        work++
                        if (py < top || py >= bottom) continue
                        val rowMask = if (centerOnly) full else ((1 shl ss) - 1) shl (sy * ss)
                        var firstUncovered = x0
                        while (firstUncovered <= x1) {
                            if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                            work++
                            if (mask[y * grid.width + firstUncovered] and rowMask != rowMask) break
                            firstUncovered++
                        }
                        if (firstUncovered > x1) continue
                        var count = 0
                        if (monotone) {
                            while (true) {
                                if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                                work++
                                val next = if (forward + 1 == last) first else forward + 1
                                if (rasterPath.y(next) > py) { crossingEdges[count++] = forward; break }
                                forward = next
                            }
                            while (true) {
                                if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                                work++
                                val previous = if (backward == first) last - 1 else backward - 1
                                if (rasterPath.y(previous) > py) { crossingEdges[count++] = previous; break }
                                backward = previous
                            }
                        } else {
                            var ay = rasterPath.y(first)
                            for (i in first until last) {
                                if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                                if (work++ % 256 == 0L && cancelled()) return BrushTileBuild.Cancelled
                                val j = if (i + 1 == last) first else i + 1
                                val by = rasterPath.y(j)
                                if ((ay <= py) != (by <= py)) crossingEdges[count++] = i
                                ay = by
                            }
                        }
                        if (count == 0) continue
                        if (!centerOnly && usePressureSpans && monotone && x1 - firstUncovered + 1 >= 2) {
                            val begin = firstUncovered * ss
                            val end = (x1 + 1) * ss
                            // Each crossing contributes to winding on the left of its edge. Use the
                            // original strictly signed cross product to classify the same lattice.
                            fun firstOutside(edge: Int): Int {
                                val next = if (edge + 1 == last) first else edge + 1
                                val ax = rasterPath.x(edge)
                                val ay = rasterPath.y(edge)
                                val dx = rasterPath.x(next) - ax
                                val dy = rasterPath.y(next) - ay
                                var low = begin
                                var high = end
                                while (low < high) {
                                    if (work >= maxEdgeTests) return -1
                                    work++
                                    val sample = (low + high) / 2
                                    val px = grid.origin.x + (sample / ss + (sample % ss + 0.5) / ss) * grid.pixelSize
                                    val cross = dx * (py - ay) - (px - ax) * dy
                                    if (if (dy > 0) cross > 0 else cross < 0) low = sample + 1 else high = sample
                                }
                                return low
                            }
                            val a = firstOutside(crossingEdges[0])
                            val b = firstOutside(crossingEdges[1])
                            if (a < 0 || b < 0) return BrushTileBuild.Rejected("raster-work-budget")
                            for (sample in minOf(a, b) until maxOf(a, b)) {
                                if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                                work++
                                val pixel = y * grid.width + sample / ss
                                val before = mask[pixel]
                                mask[pixel] = before or (1 shl (sy * ss + sample % ss))
                                if (before != full && mask[pixel] == full) fullPixels++
                            }
                            continue
                        }
                        for (x in firstUncovered..x1) {
                            val pixel = y * grid.width + x
                            for (sx in 0 until samples) {
                                if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                                work++
                                val bit = if (centerOnly) full else 1 shl (sy * ss + sx)
                                val before = mask[pixel]
                                if (before and bit == bit) continue
                                val px = grid.origin.x + (x + (sx + 0.5) / samples) * grid.pixelSize
                                var winding = 0
                                for (edge in 0 until count) {
                                    if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                                    if (work++ % 256 == 0L && cancelled()) return BrushTileBuild.Cancelled
                                    val i = crossingEdges[edge]
                                    val j = if (i + 1 == last) first else i + 1
                                    val ax = rasterPath.x(i)
                                    val ay = rasterPath.y(i)
                                    val by = rasterPath.y(j)
                                    val cross = (rasterPath.x(j) - ax) * (py - ay) - (px - ax) * (by - ay)
                                    val fromBelow = ay <= py
                                    if (fromBelow && cross > 0) winding++
                                    if (!fromBelow && cross < 0) winding--
                                }
                                if (winding != 0) {
                                    mask[pixel] = before or bit
                                    if (mask[pixel] == full) fullPixels++
                                }
                            }
                        }
                    }
                    continue
                }
                for (y in y0..y1) for (x in x0..x1) {
                    val pixel = y * grid.width + x
                    if (mask[pixel] == full) continue
                    for (sy in 0 until samples) for (sx in 0 until samples) {
                        val bit = if (centerOnly) full else 1 shl (sy * ss + sx)
                        if (mask[pixel] and bit == bit) continue
                        val px = grid.origin.x + (x + (sx + 0.5) / samples) * grid.pixelSize
                        val py = grid.origin.y + (y + (sy + 0.5) / samples) * grid.pixelSize
                        var winding = 0
                        var ay = rasterPath.y(first)
                        for (i in first until last) {
                            if (work >= maxEdgeTests) return BrushTileBuild.Rejected("raster-work-budget")
                            if (work++ % 256 == 0L && cancelled()) return BrushTileBuild.Cancelled
                            val j = if (i + 1 == last) first else i + 1
                            val by = rasterPath.y(j)
                            val fromBelow = ay <= py
                            if (fromBelow != (by <= py)) {
                                val ax = rasterPath.x(i)
                                val cross = (rasterPath.x(j) - ax) * (py - ay) - (px - ax) * (by - ay)
                                if (fromBelow && cross > 0) winding++
                                if (!fromBelow && cross < 0) winding--
                            }
                            ay = by
                        }
                        if (winding != 0) {
                            val before = mask[pixel]
                            mask[pixel] = before or bit
                            if (mask[pixel] == full && before != full) fullPixels++
                        }
                    }
                }
            }
        }
        if (cancelled()) return BrushTileBuild.Cancelled
        val coverageRectangle = when {
            !reuseCrossingRows -> CoverageRectangle(0, 0, grid.width, grid.height)
            coveredRight == 0 -> CoverageRectangle(0, 0, 0, 0)
            else -> CoverageRectangle(coveredLeft, coveredTop, coveredRight, coveredBottom)
        }
        return BrushTileBuild.Ready(BrushTileMaskPoc(frame, geometryKey, stroke.layerId, grid, mask, alpha, sceneTolerance, segmentsPerChunk,
            if (swept) "swept-disc-subpixel-union-draft-1" else "chunked-subpixel-union-draft-1",
            coverageRectangle), candidates.size, built, vertices, work, peakWorking, contourVertexTests)
    }

    private fun thickPressureBridge(index: Int, threshold: Double): Boolean {
        val points = stroke.samples
        val a = points.pressure(index - 1).toDouble()
        val b = points.pressure(index).toDouble()
        val minimumScale = 0.25 + 0.75 * minOf(a, b)
        if (minimumScale <= threshold) return false
        val distance = hypot(points.x(index) - points.x(index - 1), points.y(index) - points.y(index - 1))
        if (!distance.isFinite() || distance <= 0.0) return false
        val slope = abs(a - b) * stroke.brush.width * 0.375 / distance
        // The tangent separation is at least the smaller diameter times sqrt(1 - slope²).
        // Keep rapid changes on the full lattice and allow for rounding at the threshold.
        return slope <= 0.5 && minimumScale * sqrt((1 - slope) * (1 + slope)) > threshold * (1 + 1e-12)
    }

    companion object {
        fun build(frame: FrameToken, stroke: StrokeObject, segmentsPerChunk: Int = 128,
            maxChunks: Int = 4096, maxBoundsBytes: Long = 128 * 1024, cancelled: () -> Boolean = { false },
        ): ChunkedBrushBuild {
            require(segmentsPerChunk in 1..1024 && maxChunks in 1..4096 && maxBoundsBytes > 0)
            if (cancelled()) return ChunkedBrushBuild.Cancelled
            if (stroke.samples.size > 200000) return ChunkedBrushBuild.Rejected("sample-budget")
            if (stroke.brush.algorithmVersion != 1) return ChunkedBrushBuild.Rejected("unsupported-brush-version")
            if (stroke.transform.inverseOrNull() == null) return ChunkedBrushBuild.Rejected("noninvertible-transform")
            val chunks = maxOf(1, (stroke.samples.size - 1 + segmentsPerChunk - 1) / segmentsPerChunk)
            if (chunks > maxChunks || chunks * 32L > maxBoundsBytes) return ChunkedBrushBuild.Rejected("catalog-budget")
            val boxes = DoubleArray(chunks * 4)
            val entries = ArrayList<SpatialEntry>(chunks)
            for (id in 0 until chunks) {
                val start = id * segmentsPerChunk; val end = minOf(stroke.samples.size - 1, start + segmentsPerChunk)
                var left = Double.POSITIVE_INFINITY; var top = Double.POSITIVE_INFINITY
                var right = Double.NEGATIVE_INFINITY; var bottom = Double.NEGATIVE_INFINITY
                for (i in start..end) {
                    if (i % 256 == 0 && cancelled()) return ChunkedBrushBuild.Cancelled
                    left = minOf(left, stroke.samples.x(i)); right = maxOf(right, stroke.samples.x(i))
                    top = minOf(top, stroke.samples.y(i)); bottom = maxOf(bottom, stroke.samples.y(i))
                }
                val r = stroke.brush.width / 2
                val t = stroke.transform
                val x0 = left - r; val x1 = right + r; val y0 = top - r; val y1 = bottom + r
                val xs = doubleArrayOf(t.a * x0 + t.c * y0 + t.tx, t.a * x1 + t.c * y0 + t.tx,
                    t.a * x1 + t.c * y1 + t.tx, t.a * x0 + t.c * y1 + t.tx)
                val ys = doubleArrayOf(t.b * x0 + t.d * y0 + t.ty, t.b * x1 + t.d * y0 + t.ty,
                    t.b * x1 + t.d * y1 + t.ty, t.b * x0 + t.d * y1 + t.ty)
                if (xs.any { !it.isFinite() || abs(it) > 1e12 } || ys.any { !it.isFinite() || abs(it) > 1e12 })
                    return ChunkedBrushBuild.Rejected("coordinate-range")
                val bounds = BoundsD(xs.min(), ys.min(), xs.max(), ys.max())
                boxes[id * 4] = bounds.left; boxes[id * 4 + 1] = bounds.top
                boxes[id * 4 + 2] = bounds.right; boxes[id * 4 + 3] = bounds.bottom
                entries.add(SpatialEntry(id, bounds))
            }
            if (cancelled()) return ChunkedBrushBuild.Cancelled
            val index = PackedRTreePoc(entries)
            if (cancelled()) return ChunkedBrushBuild.Cancelled
            return ChunkedBrushBuild.Ready(ChunkedBrushPoc(frame, stroke, segmentsPerChunk, boxes, index))
        }
    }
}

internal fun pressureWidthThreshold(stroke: StrokeObject, pixelSize: Double): Double {
    val inverse = stroke.transform.inverseOrNull() ?: return Double.POSITIVE_INFINITY
    val row = maxOf(abs(inverse.a) + abs(inverse.c), abs(inverse.b) + abs(inverse.d))
    val column = maxOf(abs(inverse.a) + abs(inverse.b), abs(inverse.c) + abs(inverse.d))
    // sqrt(||A^-1||_1 ||A^-1||_inf) bounds the inverse spectral norm. Reserve 1.75
    // pixels of diameter for a center-lattice gap and the swept contour's edge deviation.
    return 1.75 * pixelSize * sqrt(row) * sqrt(column) / stroke.brush.width
}
