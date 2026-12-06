package dev.notecore.canvas.prototype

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
) {
    private var output: BrushTilePixelsPoc.Companion.Composition? = null
    private var objects: List<SceneObject> = emptyList()
    private var index: PackedRTreePoc? = null
    private var tile: BrushTileGridPoc? = null
    private var candidates: List<Int> = emptyList()
    private var candidate = 0
    private var x = 0
    private var y = 0
    var slices = 0; private set
    var work = 0L; private set
    private var terminal = false
    data class Step(val more: Boolean, val pixels: BrushTilePixelsPoc? = null, val failure: String? = null)

    fun advance(cancelled: () -> Boolean): Step {
        check(!terminal); slices++
        fun fail(reason: String): Step { terminal = true; clear(); return Step(false, failure = reason) }
        if (cancelled()) return fail("cancelled")
        if (output == null) {
            val selected = mutableListOf<SceneObject>()
            val entries = mutableListOf<SpatialEntry>()
            work = grid.width * grid.height * 4L + scene.objectCount
            scene.forEachSceneObject { obj ->
                if (cancelled()) return@forEachSceneObject
                if (obj.layerId == layer) {
                    entries.add(SpatialEntry(selected.size, obj.bounds()))
                    selected.add(obj)
                }
                if (obj is StrokeObject) work += obj.samples.size
            }
            if (cancelled()) return fail("cancelled")
            if (work > maxWork) return fail("page-work-budget")
            objects = selected; index = PackedRTreePoc(entries)
            output = BrushTilePixelsPoc.Companion.Composition(frame, layer, grid)
            return Step(true)
        }
        if (tile == null) {
            val next = BrushTileGridPoc(PointD(grid.origin.x + x * grid.pixelSize, grid.origin.y + y * grid.pixelSize),
                minOf(TILE, grid.width - x), minOf(TILE, grid.height - y), grid.pixelSize, grid.samplesPerAxis)
            val query = checkNotNull(index).query(next.bounds)
            work += query.entryTests + query.nodeTests
            if (work > maxWork) return fail("page-work-budget")
            candidates = query.ids.sorted(); candidate = 0; tile = next
        }
        val current = checkNotNull(tile)
        if (candidate < candidates.size) {
            val obj = objects[candidates[candidate]]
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
                when (val rendered = catalog.renderSwept(frame, current, maxWorkingBytes = renderBytes,
                    maxEdgeTests = available, projectSegment = true, reuseCrossingRows = true,
                    sweepMonotoneRows = mixedRaster != null, pressureSpans = pressureSpans, cancelled = cancelled)) {
                    is BrushTileBuild.Ready -> {
                        val blendWork = rendered.tile.coverageRectangle.channels
                        if (blendWork > available - rendered.edgeTests) return fail("page-work-budget")
                        work += rendered.edgeTests + blendWork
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
    private fun clear() { output = null; objects = emptyList(); index = null; tile = null; candidates = emptyList() }
    companion object {
        const val TILE = 32
        const val MAX_SLICE_WORK = 20_000_000L
        /** Logical reserve for selected references, bounds/tree construction and query scratch.
         * Includes preparation temporaries; not an ART/Kotlin Native heap bound.
         */
        fun planningBytes(objects: Int) = 4096L + objects * 512L
    }
}
