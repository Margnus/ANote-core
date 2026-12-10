package dev.notecore.canvas.prototype

import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/** Original App bridge. Its derived plans never modify or take ownership of accepted real samples. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
object ControlledPressureInk {
    fun requiresStagedPressure(scene: SceneSnapshot, layer: LayerId): Boolean = scene.requiresStagedPressure(layer)

    fun sealedSegmentCount(points: Int): Int = maxOf(0, (points - 1) / SweptDiscGeometryPoc.SEGMENT_EDGES)

    /** Keep the input's identity and derived geometry only. The replay session owns all raw points. */
    class Active {
        private var owner: String? = null
        private var pointCount = 0
        private var plans: List<BrushPathPlan>? = null

        fun clear() { owner = null; pointCount = 0; plans = null }

        fun update(key: String, input: InputReplaySession, maxPoints: Int): List<BrushPathPlan>? {
            val count = input.activeRealSamples
            if (count !in 1..maxPoints) { clear(); return null }
            if (key != owner || count < pointCount) clear()
            if (owner == key && count == pointCount) return plans
            val reused = plans.orEmpty().take(sealedSegmentCount(pointCount))
            val next = reused.toMutableList()
            for (segment in reused.size until SweptDiscGeometryPoc.segmentCount(count)) {
                val accepted = input.pressurePresentation(maxPoints, segment) ?: run { clear(); return null }
                val plan = plan(accepted.samples, accepted.target.brush, Affine2D(), 0) ?: run { clear(); return null }
                next.add(plan)
            }
            owner = key; pointCount = count; plans = next
            return next
        }
    }

    fun committed(stroke: StrokeObject): List<BrushPathPlan>? {
        if (stroke.brush.kind != BrushKind.PRESSURE) return null
        val plans = mutableListOf<BrushPathPlan>()
        var vertices = 0
        for (segment in 0 until SweptDiscGeometryPoc.segmentCount(stroke.samples)) {
            val plan = plan(stroke.samples, stroke.brush, stroke.transform, segment) ?: return null
            vertices += plan.vertexCount
            if (vertices > 400_000) return null
            plans.add(plan)
        }
        return plans
    }

    private fun plan(samples: StrokeSamples, brush: BrushSpec, transform: Affine2D, segment: Int): BrushPathPlan? {
        // Fixed precision for native fallback and active preview, matching isolated hit tests.
        val a = transform.a * 8; val b = transform.b * 8; val c = transform.c * 8; val d = transform.d * 8
        if (!a.isFinite() || !b.isFinite() || !c.isFinite() || !d.isFinite()) return null
        val target = Affine2D(a = a, b = b, c = c, d = d)
        val geometry = SweptDiscGeometryPoc.buildSegment(samples, segment, brush, target) as? SweptDiscBuild.Ready ?: return null
        return (BrushPathPlanner.prepare(geometry.geometry, transform, BrushPathPrecision.FLOAT32) as? BrushPathPlanResult.Ready)?.plan
    }
}
