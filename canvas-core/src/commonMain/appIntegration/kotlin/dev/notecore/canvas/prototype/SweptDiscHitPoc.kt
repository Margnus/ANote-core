package dev.notecore.canvas.prototype

import kotlin.math.abs
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/** Kotlin-only bridge for the original controlled mixed preview. Excluded from the SDK candidate. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
class ControlledMixedStrokeHits {
    data class Result(val ids: List<ObjectId>, val rejection: String? = null)
    internal var indexedPage: SweptDiscPageHitPoc? = null
        private set

    fun query(scene: SceneSnapshot, layer: LayerId, points: List<PointD>, eraserRadius: Double?): Result {
        val gesture = if (eraserRadius == null) SweptDiscGesturePoc.Lasso(points)
            else SweptDiscGesturePoc.Eraser(points, eraserRadius)
        if (gesture.boundsOrNull() == null) return Result(emptyList(), "invalid-gesture")
        val current = indexedPage
        val build = if (current?.matches(scene, layer) == true) SweptDiscPageBuildPoc.Ready(current)
            else if (current?.canAdvance(scene, layer) == true) current.advance(scene)
            else SweptDiscPageHitPoc.build(scene, 0, layer)
        val page = when (val built = build) {
            is SweptDiscPageBuildPoc.Ready -> built.page
            is SweptDiscPageBuildPoc.Rejected -> return Result(emptyList(), built.reason)
        }
        indexedPage = page
        val frame = FrameToken(scene.id, scene.revision, 0, 0, 0, 0)
        return when (val hit = page.query(scene, frame, gesture)) {
            is SweptDiscPageQueryPoc.Ready -> Result(hit.ids)
            is SweptDiscPageQueryPoc.Rejected -> Result(emptyList(), hit.reason)
        }
    }
}

internal sealed interface SweptDiscGesturePoc {
    val points: List<PointD>
    data class Eraser(override val points: List<PointD>, val radius: Double) : SweptDiscGesturePoc
    data class Lasso(override val points: List<PointD>) : SweptDiscGesturePoc

    fun boundsOrNull(): BoundsD? {
        val padding = when (this) {
            is Eraser -> if (radius in 0.0..256.0 && radius * radius > 0.0) radius else return null
            is Lasso -> 0.0
        }
        val minimum = if (this is Lasso) 3 else 1
        if (points.size !in minimum..4096 || points.any { abs(it.x) > 1e9 || abs(it.y) > 1e9 }) return null
        return BoundsD(points.minOf { it.x } - padding, points.minOf { it.y } - padding,
            points.maxOf { it.x } + padding, points.maxOf { it.y } + padding)
    }

    val edgeCount: Int
        get() = if (this is Lasso) points.size else PolylineGeometry.segmentCount(points.size)
}

internal sealed interface SweptDiscHitPoc {
    data class Complete(val hit: Boolean, val chargedWork: Long, val candidateChunks: Int) : SweptDiscHitPoc
    data class Rejected(val reason: String) : SweptDiscHitPoc
}

internal sealed interface SweptDiscPageBuildPoc {
    data class Ready(val page: SweptDiscPageHitPoc) : SweptDiscPageBuildPoc
    data class Rejected(val reason: String) : SweptDiscPageBuildPoc
}

internal data class SweptDiscPageHitBudgetPoc(
    val indexEntryTests: Int = 10_132,
    val indexNodeTests: Int = 10_132,
    val candidates: Int = 256,
    val catalogSamples: Int = 200_000,
    val work: Long = 4_000_000,
    val workingBytes: Long = 1024 * 1024,
    val hits: Int = 128,
) {
    init {
        require(indexEntryTests >= 0 && indexNodeTests >= 0 && candidates in 0..10_132 && hits in 0..10_132)
        require(catalogSamples in 0..1_020_000 && work > 0 && workingBytes in 0..64L * 1024 * 1024)
    }
}

internal sealed interface SweptDiscPageQueryPoc {
    data class Ready(val ids: List<ObjectId>, val candidates: Int, val catalogSamples: Int,
                     val chargedWork: Long) : SweptDiscPageQueryPoc
    data class Rejected(val reason: String) : SweptDiscPageQueryPoc
}

/** Immutable broad phase for one layer of an existing canonical root. The root owns all samples.
 * Results preserve scene order. A later object can veto the entire gesture.
 */
internal class SweptDiscPageHitPoc private constructor(
    private val sceneIdentity: Any,
    private val layer: LayerId,
    private val rows: Map<ObjectId, Row>,
    private val nextHandle: Int,
    private val index: IncrementalSpatialIndexPoc,
    private val maxSourceSamples: Int,
    internal val boundsSamplesVisited: Int,
) {
    private data class Row(val entry: SpatialEntry, val order: Int, val sampleIdentity: Any,
                           val brush: BrushSpec, val transform: Affine2D)
    private val idsByHandle = rows.entries.associateBy { it.value.entry.id }
    private val stamp get() = index.stamp
    internal val overlayCount get() = index.overlayCount

    fun matches(scene: SceneSnapshot, layer: LayerId): Boolean = scene.cacheIdentity === sceneIdentity && layer == this.layer

    fun canAdvance(scene: SceneSnapshot, layer: LayerId): Boolean =
        layer == this.layer && scene.id == stamp.sceneId && stamp.revision != Long.MAX_VALUE && scene.revision == stamp.revision + 1

    fun advance(scene: SceneSnapshot): SweptDiscPageBuildPoc =
        if (canAdvance(scene, layer)) prepare(scene, stamp.sessionGeneration, layer, maxSourceSamples, this)
        else SweptDiscPageBuildPoc.Rejected("stale-content")

    fun query(current: SceneSnapshot, frame: FrameToken, gesture: SweptDiscGesturePoc,
              budget: SweptDiscPageHitBudgetPoc = SweptDiscPageHitBudgetPoc()): SweptDiscPageQueryPoc {
        fun reject(reason: String) = SweptDiscPageQueryPoc.Rejected(reason)
        if (!matches(current, layer) || frame.sceneId != stamp.sceneId || frame.sceneRevision != stamp.revision ||
            frame.sessionGeneration != stamp.sessionGeneration) return reject("stale-content")
        if (gesture.points.size.toLong() > budget.work) return reject("page-hit-work-budget")
        val bounds = gesture.boundsOrNull() ?: return reject("invalid-gesture")
        val broad = when (val result = index.query(stamp, bounds, budget.indexEntryTests, budget.indexNodeTests,
            minOf(budget.candidates.toLong(), budget.workingBytes / CANDIDATE_BYTES).toInt())) {
            is SpatialIndexQueryPoc.Ready -> result.query
            is SpatialIndexQueryPoc.Rejected -> return reject("page-hit-index-budget")
        }
        var work = gesture.points.size.toLong() + broad.entryTests + broad.nodeTests
        if (work > budget.work) return reject("page-hit-work-budget")
        val candidateBytes = broad.ids.size * CANDIDATE_BYTES
        var samples = 0
        val hits = mutableListOf<ObjectId>()
        for (handle in broad.ids.sortedBy { idsByHandle.getValue(it).value.order }) {
            val stroke = checkNotNull(current.find(idsByHandle.getValue(handle).key))
            if (stroke.samples.size > budget.catalogSamples - samples) return reject("page-hit-catalog-budget")
            samples += stroke.samples.size
            val catalogBytes = SweptDiscGeometryPoc.segmentCount(stroke.samples) * 72L
            val available = budget.workingBytes - candidateBytes - hits.size * HIT_BYTES - catalogBytes
            if (available <= 0) return reject("page-hit-working-budget")
            if (work == budget.work) return reject("page-hit-work-budget")
            val catalog = when (val built = ChunkedBrushPoc.build(frame, stroke)) {
                is ChunkedBrushBuild.Ready -> built.catalog
                is ChunkedBrushBuild.Rejected -> return reject(built.reason)
                ChunkedBrushBuild.Cancelled -> return reject("cancelled")
            }
            when (val hit = catalog.hitSwept(frame, gesture, HIT_PIXEL_SIZE, budget.work - work, available)) {
                is SweptDiscHitPoc.Rejected -> return reject(hit.reason)
                is SweptDiscHitPoc.Complete -> {
                    work += hit.chargedWork
                    if (hit.hit) {
                        if (hits.size == budget.hits) return reject("page-hit-result-budget")
                        if (candidateBytes + (hits.size + 1) * HIT_BYTES > budget.workingBytes)
                            return reject("page-hit-working-budget")
                        hits.add(stroke.id)
                    }
                }
            }
        }
        return SweptDiscPageQueryPoc.Ready(hits.toList(), broad.ids.size, samples, work)
    }

    companion object {
        // The geometry builder uses a 0.125 target-unit tolerance, so this fixes its
        // maximum deviation at 1/64 scene unit, independent of display scale.
        private const val HIT_PIXEL_SIZE = 0.125
        private const val CANDIDATE_BYTES = 8L
        private const val HIT_BYTES = 16L

        fun build(scene: SceneSnapshot, sessionGeneration: Long, layer: LayerId,
                  maxSourceSamples: Int = 1_020_000): SweptDiscPageBuildPoc =
            prepare(scene, sessionGeneration, layer, maxSourceSamples, null)

        private fun prepare(scene: SceneSnapshot, sessionGeneration: Long, layer: LayerId, maxSourceSamples: Int,
                            previous: SweptDiscPageHitPoc?): SweptDiscPageBuildPoc {
            require(sessionGeneration >= 0 && maxSourceSamples in 0..1_020_000)
            if (scene.objectCount > 10_132) return SweptDiscPageBuildPoc.Rejected("page-hit-object-budget")
            val rows = linkedMapOf<ObjectId, Row>()
            var handle = previous?.nextHandle ?: 0
            // Leave room for every possible new member before incrementing the handle.
            if (handle > Int.MAX_VALUE - scene.objectCount) return build(scene, sessionGeneration, layer, maxSourceSamples)
            var samples = 0
            var boundsSamples = 0
            var failure: String? = null
            scene.forEachSceneObject { obj ->
                if (failure != null || obj !is StrokeObject || obj.layerId != layer) return@forEachSceneObject
                if (obj.brush.algorithmVersion != 1) failure = "unsupported-brush-version"
                else if (obj.samples.size > 200_000 || obj.samples.size > maxSourceSamples - samples)
                    failure = "page-hit-source-budget"
                else {
                    samples += obj.samples.size
                    val old = previous?.rows?.get(obj.id)
                    val order = rows.size
                    rows[obj.id] = if (old != null && old.sampleIdentity === obj.samples.cacheIdentity &&
                        old.brush == obj.brush && old.transform == obj.transform) {
                        if (old.order == order) old else old.copy(order = order)
                    } else {
                        boundsSamples += obj.samples.size
                        Row(SpatialEntry(old?.entry?.id ?: handle++, obj.bounds()), order,
                            obj.samples.cacheIdentity, obj.brush, obj.transform)
                    }
                }
            }
            failure?.let { return SweptDiscPageBuildPoc.Rejected(it) }
            val stamp = SpatialContentStampPoc(scene.id, scene.revision, sessionGeneration)
            val changes = if (previous == null) emptyList() else buildList {
                for ((id, old) in previous.rows) if (id !in rows) add(SpatialChangePoc(old.entry, null))
                for ((id, row) in rows) {
                    val old = previous.rows[id]?.entry
                    if (old != row.entry) add(SpatialChangePoc(old, row.entry))
                }
            }
            val updated = if (previous == null) null else when (val result = previous.index.advance(previous.stamp, stamp, changes)) {
                is SpatialIndexUpdatePoc.Ready -> result.index
                is SpatialIndexUpdatePoc.Rejected, SpatialIndexUpdatePoc.Cancelled -> null
            }
            // A large edit or full overlay repacks the checked bounds already computed above.
            val index = updated ?: IncrementalSpatialIndexPoc.create(stamp, rows.values.map { it.entry }, maxObjects = 10_132)
            return SweptDiscPageBuildPoc.Ready(SweptDiscPageHitPoc(scene.cacheIdentity, layer, rows, handle, index,
                maxSourceSamples, boundsSamples))
        }
    }
}

/** The contours are the same closed disc/bridge union consumed by the software rasterizer.
 * Gesture distances remain in scene space, even when the stroke has an affine transform.
 */
internal fun BrushPathPlan.intersects(gesture: SweptDiscGesturePoc): Boolean {
    val gesturePoints = gesture.points
    val radius = (gesture as? SweptDiscGesturePoc.Eraser)?.radius ?: 0.0
    val radiusSquared = radius * radius
    val probe = gesturePoints.first()
    for (contour in 0 until contourCount) {
        val start = contourStart(contour)
        val end = contourEnd(contour)
        val anchor = PointD(x(start), y(start))
        if (gesture is SweptDiscGesturePoc.Lasso && PolylineGeometry.pointInPolygon(anchor, gesturePoints)) return true
        var containsProbe = false
        var a = PointD(x(end - 1), y(end - 1))
        for (vertex in start until end) {
            val b = PointD(x(vertex), y(vertex))
            if ((a.y > probe.y) != (b.y > probe.y) && probe.x < a.x + (probe.y - a.y) / (b.y - a.y) * (b.x - a.x)) {
                containsProbe = !containsProbe
            }
            for (edge in 0 until gesture.edgeCount) {
                val from = gesturePoints[edge]
                val to = gesturePoints.getOrElse(edge + 1) { probe }
                if (PolylineGeometry.segmentDistanceSquared(a, b, from, to) <= radiusSquared) return true
            }
            a = b
        }
        if (containsProbe) return true
    }
    return false
}
