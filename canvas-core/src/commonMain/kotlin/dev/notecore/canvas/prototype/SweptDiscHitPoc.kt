package dev.notecore.canvas.prototype

import kotlin.math.abs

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
