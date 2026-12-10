package dev.notecore.canvas.prototype

import kotlin.math.abs
import kotlin.math.sqrt

/** The host supplies an immutable resource set, charged once while retained by a page job.
 * Implementations must own no mutable UI objects. Each raster call writes into the exact tile
 * buffer without retaining it, respects the given scratch/work limits and reports consumed work.
 * The immutable object charge includes payload retained by the scene, even on other layers.
 */
internal interface MixedPageRasterPoc {
    val retainedResourceBytes: Long
    fun retainedObjectBytes(obj: SceneObject): Long?
    fun rasterize(obj: SceneObject, grid: BrushTileGridPoc, target: ByteArray, scratchBytes: Long,
        maxWork: Long, cancelled: () -> Boolean,
    ): Long?
}

/** One worker-owned atlas; only finish transfers pixels. The scene is canonical and immutable.
 * A slice is bounded preparation, one candidate stroke/tile, or one empty tile. It is NOT vsync.
 * The original executor holds the whole job's reservation across every successful continuation.
 */
internal class StagedBrushPagePoc(private val scene: SceneSnapshot, private val frame: FrameToken,
    private val layer: LayerId, private val grid: BrushPixelGridPoc, private val workingBytes: Long,
    private val maxWork: Long, private val mixedRaster: MixedPageRasterPoc? = null,
    private val pressureSpans: Boolean = false,
    private val preserveThinPressure: Boolean = false,
) {
    private var output: BrushTilePixelsPoc.Companion.Composition? = null
    private var objects: List<SceneObject> = emptyList()
    private var thinStrokes: BooleanArray? = null
    private var index: PackedRTreePoc? = null
    private var tile: BrushTileGridPoc? = null
    private var candidates: List<Int> = emptyList()
    private var candidate = 0
    private var x = 0
    private var y = 0
    var slices = 0; private set
    var work = 0L; private set
    private var indexWork = 0L
    private var contourWork = 0L
    private var coverageWork = 0L
    private var inkBlendWork = 0L
    private var mixedWork = 0L
    private var terminal = false
    data class Step(val more: Boolean, val pixels: BrushTilePixelsPoc? = null, val failure: String? = null)

    // Classify the existing charge. A rejected contributor does not add its incomplete work.
    fun workBreakdown(): String {
        val preparation = work - indexWork - contourWork - coverageWork - inkBlendWork - mixedWork
        return "preparation=$preparation index=$indexWork contours=$contourWork coverage=$coverageWork " +
            "inkBlend=$inkBlendWork mixed=$mixedWork"
    }

    private fun needsFullSampling(stroke: StrokeObject, cancelled: () -> Boolean): Boolean {
        work++ // One width/transform classification per pressure stroke.
        val inverse = stroke.transform.inverseOrNull() ?: return true
        val row = maxOf(abs(inverse.a) + abs(inverse.c), abs(inverse.b) + abs(inverse.d))
        val column = maxOf(abs(inverse.a) + abs(inverse.b), abs(inverse.c) + abs(inverse.d))
        // sqrt(||A^-1||_1 ||A^-1||_inf) bounds the inverse spectral norm. Reserve 1.75
        // pixels of diameter for a center-lattice gap and the swept contour's edge deviation.
        val widthThreshold = 1.75 * grid.pixelSize * sqrt(row) * sqrt(column) / stroke.brush.width
        if (!widthThreshold.isFinite() || widthThreshold >= 1.0) return true
        if (widthThreshold < 0.25) return false
        for (index in 0 until stroke.samples.size) {
            if (index % 256 == 0 && (cancelled() || work >= maxWork)) return true
            work++
            if (0.25 + 0.75 * stroke.samples.pressure(index) <= widthThreshold) return true
        }
        return false
    }

    fun advance(cancelled: () -> Boolean): Step {
        check(!terminal); slices++
        fun fail(reason: String): Step { terminal = true; clear(); return Step(false, failure = reason) }
        if (cancelled()) return fail("cancelled")
        if (output == null) {
            val selected = mutableListOf<SceneObject>()
            val entries = mutableListOf<SpatialEntry>()
            val thin = if (preserveThinPressure) BooleanArray(scene.objectCount) else null
            work = grid.width * grid.height * 4L + scene.objectCount
            scene.forEachSceneObject { obj ->
                if (cancelled()) return@forEachSceneObject
                if (obj.layerId == layer) {
                    if (thin != null && obj is StrokeObject && obj.brush.kind == BrushKind.PRESSURE) {
                        thin[selected.size] = needsFullSampling(obj, cancelled)
                    }
                    entries.add(SpatialEntry(selected.size, obj.bounds()))
                    selected.add(obj)
                }
                if (obj is StrokeObject) work += obj.samples.size
            }
            if (cancelled()) return fail("cancelled")
            if (work > maxWork) return fail("page-work-budget")
            objects = selected; index = PackedRTreePoc(entries); thinStrokes = thin
            output = BrushTilePixelsPoc.Companion.Composition(frame, layer, grid, preserveThinPressure = preserveThinPressure)
            return Step(true)
        }
        if (tile == null) {
            val next = BrushTileGridPoc(PointD(grid.origin.x + x * grid.pixelSize, grid.origin.y + y * grid.pixelSize),
                minOf(TILE, grid.width - x), minOf(TILE, grid.height - y), grid.pixelSize, grid.samplesPerAxis)
            val query = checkNotNull(index).query(next.bounds)
            val queryWork = query.entryTests + query.nodeTests
            indexWork += queryWork
            work += queryWork
            if (work > maxWork) return fail("page-work-budget")
            candidates = query.ids.sorted(); candidate = 0; tile = next
        }
        val current = checkNotNull(tile)
        if (candidate < candidates.size) {
            val index = candidates[candidate]
            val obj = objects[index]
            val channels = current.width * current.height * 4L
            val available = minOf(MAX_SLICE_WORK, maxWork - work)
            if (available <= 0) return fail("page-work-budget")
            val atlas = checkNotNull(output)
            if (obj is StrokeObject) {
                val catalogBytes = SweptDiscGeometryPoc.segmentCount(obj.samples) * 72L
                val renderBytes = workingBytes - catalogBytes
                if (renderBytes <= 0) return fail("page-working-budget")
                val catalog = when (val built = ChunkedBrushPoc.build(frame, obj, cancelled = cancelled)) {
                    is ChunkedBrushBuild.Ready -> built.catalog
                    is ChunkedBrushBuild.Rejected -> return fail(built.reason)
                    ChunkedBrushBuild.Cancelled -> return fail("cancelled")
                }
                val strokeGrid = if (thinStrokes?.get(index) == true) current.copy(samplesPerAxis = 2) else current
                when (val rendered = catalog.renderSwept(frame, strokeGrid, maxWorkingBytes = renderBytes,
                    maxEdgeTests = available, projectSegment = true, reuseCrossingRows = true,
                    sweepMonotoneRows = mixedRaster != null, pressureSpans = pressureSpans, cancelled = cancelled)) {
                    is BrushTileBuild.Ready -> {
                        val blendWork = rendered.tile.coverageRectangle.channels
                        if (blendWork > available - rendered.edgeTests) return fail("page-work-budget")
                        work += rendered.edgeTests + blendWork
                        contourWork += rendered.contourVertexTests
                        coverageWork += rendered.edgeTests - rendered.contourVertexTests
                        inkBlendWork += blendWork
                        if (!atlas.over(rendered.tile, obj.brush.argb and 0xffffff, cancelled, x, y))
                            return fail("cancelled")
                    }
                    is BrushTileBuild.Rejected -> return fail(rendered.reason)
                    BrushTileBuild.Cancelled -> return fail("cancelled")
                }
            } else {
                val raster = mixedRaster ?: return fail("unsupported-page-object")
                // Charge zeroing the source tile separately from blending it into the atlas.
                if (available <= 2 * channels) return fail("page-work-budget")
                if (workingBytes < channels) return fail("page-working-budget")
                val source = ByteArray(channels.toInt())
                val consumed = raster.rasterize(obj, current, source, workingBytes - channels,
                    available - 2 * channels, cancelled)
                if (cancelled()) return fail("cancelled")
                if (consumed == null || consumed !in 0..(available - 2 * channels)) return fail("page-object-raster")
                work += consumed + 2 * channels
                mixedWork += consumed + 2 * channels
                if (!atlas.overRgba(source, current.width, current.height, x, y, cancelled)) return fail("cancelled")
            }
            candidate++
        }
        if (candidate == candidates.size) {
            tile = null; candidates = emptyList()
            x += TILE
            if (x >= grid.width) { x = 0; y += TILE }
        }
        if (cancelled()) return fail("cancelled")
        if (y < grid.height) return Step(true)
        val pixels = checkNotNull(output).finish()
        terminal = true; clear()
        return Step(false, pixels)
    }
    private fun clear() { output = null; objects = emptyList(); index = null; tile = null; candidates = emptyList(); thinStrokes = null }
    companion object {
        const val TILE = 32
        const val MAX_SLICE_WORK = 20_000_000L
        /** Logical reserve for selected references, bounds/tree construction and query scratch.
         * Includes preparation temporaries; not an ART/Kotlin Native heap bound.
         */
        fun planningBytes(objects: Int) = 4096L + objects * 512L
    }
}
