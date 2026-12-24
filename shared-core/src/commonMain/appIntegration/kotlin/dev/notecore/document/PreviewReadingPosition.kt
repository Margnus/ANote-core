package dev.notecore.document

import dev.notecore.canvas.preview.PreviewViewport

/** Preview platform bridge. Capture on the editor owner, then pass only immutable strings to IO. */
object PreviewReadingPosition {
    fun capture(space: String, note: PagedPreviewNotebook, viewport: PreviewViewport, previous: String?): String? {
        val sequence = if (previous == null) 0L else
            PositionRecord.forDocument(space, note.documentId, previous)?.sequence ?: return null
        if (sequence == Long.MAX_VALUE || note.hasActiveStroke || note.hasPendingStroke) return null
        val position = ReadingPositionRules.capture(space, note, viewport).position ?: return null
        return PositionRecord(sequence + 1, position).encode()
    }

    /** Serialize this check with replacement. Do not acknowledge until platform commit succeeds. */
    fun accepts(space: String, document: String, current: String?, proposed: String): Boolean =
        PositionRecord.accepts(space, document, current, proposed)

    fun restore(space: String, note: PagedPreviewNotebook, viewport: PreviewViewport, saved: String): Boolean {
        val record = PositionRecord.forDocument(space, note.documentId, saved) ?: return false
        return ReadingPositionRules.restore(space, note, viewport, record.position) == null
    }
}
