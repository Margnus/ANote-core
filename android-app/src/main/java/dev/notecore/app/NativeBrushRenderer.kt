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

    internal class ActivePressurePath {
        private val prefix = Path()
        private val sealed = mutableListOf<BrushPathPlan>()
        private var frame: List<BrushPathPlan>? = null
        private var renderer: NativeBrushRenderer? = null
        var tailConversions = 0; private set
        val sealedConversions: Int get() = sealed.size
        val hasFrame: Boolean get() = frame != null

        fun update(plans: List<BrushPathPlan>?, sealedCount: Int): NativeBrushRenderer? {
            if (plans === frame) return renderer
            if (plans == null) { clear(); return null }
            val source = plans.first().argb
            if (sealed.size > sealedCount || sealed.indices.any { sealed[it] !== plans[it] }) clear()
            for (segment in sealed.size until sealedCount) {
                append(prefix, plans[segment], source)
                sealed.add(plans[segment])
            }
            // Copy the native path, then append only the changing contours. A single
            // winding fill preserves opacity even where both segments cover a pixel.
            val combined = Path(prefix)
            for (segment in sealed.size until plans.size) {
                append(combined, plans[segment], source)
                tailConversions++
            }
            renderer = make(combined, source)
            frame = plans
            return renderer
        }

        fun clear() {
            prefix.reset(); sealed.clear(); frame = null; renderer = null; tailConversions = 0
        }
    }

    companion object {
        fun prepare(plan: BrushPathPlan): NativeBrushRenderer = prepare(listOf(plan))

        fun prepare(plans: List<BrushPathPlan>): NativeBrushRenderer {
            val color = plans.first().argb
            val path = Path().apply { fillType = Path.FillType.WINDING }
            for (plan in plans) append(path, plan, color)
            return make(path, color)
        }

        private fun append(path: Path, plan: BrushPathPlan, color: Int) {
            require(plan.precision == BrushPathPrecision.FLOAT32 && plan.argb == color)
            require(plan.fillRule == BrushFillRule.NON_ZERO && plan.blendMode == BrushBlendMode.SOURCE_OVER)
            for (contour in 0 until plan.contourCount) {
                val start = plan.contourStart(contour); val end = plan.contourEnd(contour)
                path.moveTo(plan.x(start).toFloat(), plan.y(start).toFloat())
                for (vertex in start + 1 until end) path.lineTo(plan.x(vertex).toFloat(), plan.y(vertex).toFloat())
                path.close()
            }
        }

        private fun make(path: Path, color: Int): NativeBrushRenderer {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL; this.color = color
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
            }
            return NativeBrushRenderer(path, paint)
        }
    }
}
