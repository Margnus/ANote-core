package dev.notecore.app

import kotlin.math.min

internal object PageSizePresets {
    const val SHORT_EDGE = 595.0
    const val A4_LONG_EDGE = 842.0
    private const val MAX_EDGE = 14_400.0

    fun a4(landscape: Boolean): Pair<Double, Double> =
        if (landscape) A4_LONG_EDGE to SHORT_EDGE else SHORT_EDGE to A4_LONG_EDGE

    fun screen(viewportWidth: Double, viewportHeight: Double): Pair<Double, Double>? {
        if (!viewportWidth.isFinite() || !viewportHeight.isFinite() || viewportWidth <= 0.0 || viewportHeight <= 0.0) {
            return null
        }
        val short = min(viewportWidth, viewportHeight)
        val width = viewportWidth / short * SHORT_EDGE
        val height = viewportHeight / short * SHORT_EDGE
        if (!width.isFinite() || !height.isFinite() || width !in 1.0..MAX_EDGE || height !in 1.0..MAX_EDGE) {
            return null
        }
        return width to height
    }
}
