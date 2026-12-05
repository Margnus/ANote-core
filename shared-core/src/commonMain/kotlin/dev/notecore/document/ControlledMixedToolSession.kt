package dev.notecore.document

import dev.notecore.canvas.prototype.ControlledMixedStrokeHits

/** Entry used by the original in-memory mixed preview hosts. No writable file representation. */
object ControlledMixedToolSession {
    @Throws(IllegalArgumentException::class)
    fun open(initial: DocumentRoot, sessionNonce: String, ownerCheck: () -> Unit): PagedPreviewNotebook {
        val note = PagedPreviewNotebook.openMixedMemoryPreview(initial, sessionNonce, ownerCheck)
        val index = ControlledMixedStrokeHits()
        note.installMixedStrokeHitQuery { scene, layer, path, radius ->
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
}
