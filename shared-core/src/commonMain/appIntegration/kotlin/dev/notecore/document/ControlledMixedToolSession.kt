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

    fun requiresStagedPressure(note: PagedPreviewNotebook): Boolean =
        note.requiresStagedPressure(ControlledPressureInk::requiresStagedPressure)

    fun committedPressurePlans(stroke: StrokeObject): List<BrushPathPlan>? = ControlledPressureInk.committed(stroke)
}

class ControlledPressureFrame internal constructor(val plans: List<BrushPathPlan>, val sealedSegmentCount: Int)

/** View-owned cache. Excluded with the controlled host bridge from the SDK candidate. */
class ControlledActivePressurePreview {
    private val active = ControlledPressureInk.Active()
    private var frame: ControlledPressureFrame? = null

    fun update(note: PagedPreviewNotebook): ControlledPressureFrame? {
        val key = note.activeInputOperationId
        val replay = note.activePressureInput()
        if (key == null || replay == null) { clear(); return null }
        val plans = active.update(key, replay, CONTROLLED_PRESSURE_POINT_LIMIT)
        if (frame?.plans !== plans) frame = plans?.let {
            ControlledPressureFrame(it, ControlledPressureInk.sealedSegmentCount(replay.activeRealSamples))
        }
        return frame
    }

    fun clear() { active.clear(); frame = null }
}
