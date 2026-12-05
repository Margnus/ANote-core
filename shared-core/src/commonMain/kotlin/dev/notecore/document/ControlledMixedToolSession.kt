package dev.notecore.document

import dev.notecore.canvas.prototype.ControlledMixedStrokeHits
import dev.notecore.canvas.prototype.ControlledPressureInk
import dev.notecore.canvas.prototype.BrushPathPlan
import dev.notecore.canvas.prototype.StrokeObject

/** Entry used by the original in-memory mixed preview hosts. No writable file representation. */
object ControlledMixedToolSession {
    @Throws(IllegalArgumentException::class)
    fun open(initial: DocumentRoot, sessionNonce: String, ownerCheck: () -> Unit): PagedPreviewNotebook {
        val note = PagedPreviewNotebook.openMixedMemoryPreview(initial, sessionNonce, ownerCheck)
        val index = ControlledMixedStrokeHits()
        note.installMixedStrokeHitQuery(pressure = true) { scene, layer, path, radius ->
            val result = index.query(scene, layer, path, radius)
            val failure = when (val reason = result.rejection) {
                null -> null
                "invalid-gesture" -> PreviewFailureKind.INVALID_ARGUMENT
                else -> if (reason.endsWith("-budget")) PreviewFailureKind.CAPACITY else PreviewFailureKind.DOCUMENT_REJECTED
            }
            MixedStrokeHitResult(result.ids, failure)
        }
        return note
    }

    fun activePressurePlan(note: PagedPreviewNotebook): BrushPathPlan? =
        note.activePressureInput()?.let { ControlledPressureInk.active(it, CONTROLLED_PRESSURE_POINT_LIMIT) }

    fun committedPressurePlan(stroke: StrokeObject): BrushPathPlan? = ControlledPressureInk.committed(stroke)
}
