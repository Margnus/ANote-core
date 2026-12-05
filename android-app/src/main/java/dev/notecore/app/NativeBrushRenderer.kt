package dev.notecore.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import dev.notecore.canvas.prototype.*

/** Native consumer of an admitted brush contour plan. */
class NativeBrushRenderer private constructor(private val path: Path, private val paint: Paint) {
    /** The plan is already in current Canvas-local target pixels; do not reapply its object/viewport matrix. */
    fun draw(canvas: Canvas) { canvas.drawPath(path, paint) }

    companion object {
        fun prepare(plan: BrushPathPlan): NativeBrushRenderer = prepare(listOf(plan))

        fun prepare(plans: List<BrushPathPlan>): NativeBrushRenderer {
            val color = plans.first().argb
            val path = Path().apply { fillType = Path.FillType.WINDING }
            for (plan in plans) {
                require(plan.precision == BrushPathPrecision.FLOAT32 && plan.argb == color)
                require(plan.fillRule == BrushFillRule.NON_ZERO && plan.blendMode == BrushBlendMode.SOURCE_OVER)
                for (contour in 0 until plan.contourCount) {
                    val start = plan.contourStart(contour); val end = plan.contourEnd(contour)
                    path.moveTo(plan.x(start).toFloat(), plan.y(start).toFloat())
                    for (vertex in start + 1 until end) path.lineTo(plan.x(vertex).toFloat(), plan.y(vertex).toFloat())
                    path.close()
                }
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL; this.color = color
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
            }
            return NativeBrushRenderer(path, paint)
        }
    }
}
