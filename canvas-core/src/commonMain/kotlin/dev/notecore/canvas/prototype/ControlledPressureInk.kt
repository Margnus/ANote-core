package dev.notecore.canvas.prototype

import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/** Original App bridge. Its derived plans never modify or take ownership of accepted real samples. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
object ControlledPressureInk {
    fun active(input: InputReplaySession, maxPoints: Int): BrushPathPlan? {
        val stroke = input.pressurePresentation(maxPoints) ?: return null
        return plan(stroke.samples, stroke.target.brush, Affine2D())
    }

    fun committed(stroke: StrokeObject): BrushPathPlan? =
        if (stroke.brush.kind == BrushKind.PRESSURE) plan(stroke.samples, stroke.brush, stroke.transform) else null

    private fun plan(samples: StrokeSamples, brush: BrushSpec, transform: Affine2D): BrushPathPlan? {
        // Fixed precision for native fallback and active preview, matching isolated hit tests.
        val a = transform.a * 8; val b = transform.b * 8; val c = transform.c * 8; val d = transform.d * 8
        if (!a.isFinite() || !b.isFinite() || !c.isFinite() || !d.isFinite()) return null
        val target = Affine2D(a = a, b = b, c = c, d = d)
        val geometry = SweptDiscGeometryPoc.build(samples, brush, target) as? SweptDiscBuild.Ready ?: return null
        return (BrushPathPlanner.prepare(geometry.geometry, transform, BrushPathPrecision.FLOAT32) as? BrushPathPlanResult.Ready)?.plan
    }
}
