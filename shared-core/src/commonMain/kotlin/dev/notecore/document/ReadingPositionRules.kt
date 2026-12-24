package dev.notecore.document

import dev.notecore.canvas.preview.PreviewViewport
import kotlin.io.encoding.Base64

internal data class ReadingPosition(
    val spaceId: String, val documentId: String, val pageId: String,
    val centerX: Double, val centerY: Double, val zoom: Double,
)
internal enum class ReadingPositionFailure {
    INVALID_RECORD, WRONG_DOCUMENT, MISSING_PAGE, INVALID_LAYOUT, VIEWPORT_MISMATCH, INPUT_OWNED, SESSION_REJECTED,
}
internal data class ReadingPositionResult(val position: ReadingPosition? = null, val failure: ReadingPositionFailure? = null)

internal object ReadingPositionRules {
    private fun validId(id: String) = id.isNotBlank() && id.length <= 128 && id.hasValidUnicode()
    private fun layout(v: PreviewViewport) = v.width in 1.0..1e7 && v.height in 1.0..1e7 && v.scale > 0
    fun valid(p: ReadingPosition) = validId(p.spaceId) && validId(p.documentId) && validId(p.pageId) &&
        p.centerX.isFinite() && p.centerY.isFinite() && p.centerX in 0.0..14400.0 && p.centerY in 0.0..14400.0 &&
        p.zoom.isFinite() && p.zoom in PreviewViewport.MIN_ZOOM..PreviewViewport.MAX_ZOOM

    fun capture(space: String, note: PagedPreviewNotebook, viewport: PreviewViewport): ReadingPositionResult {
        if (!validId(space)) return ReadingPositionResult(failure = ReadingPositionFailure.INVALID_RECORD)
        if (!layout(viewport)) return ReadingPositionResult(failure = ReadingPositionFailure.INVALID_LAYOUT)
        val page = note.currentPage
        if (viewport.pageWidth != page.width || viewport.pageHeight != page.height) {
            return ReadingPositionResult(failure = ReadingPositionFailure.VIEWPORT_MISMATCH)
        }
        val center = viewport.toScene(viewport.width / 2, viewport.height / 2)
        val record = ReadingPosition(space, note.documentId, page.id.value, center.x, center.y, viewport.zoom)
        return if (valid(record)) ReadingPositionResult(record) else ReadingPositionResult(failure = ReadingPositionFailure.INVALID_RECORD)
    }

    /** Same owner throughout; no IO, content commit, or accepted input cancellation. */
    fun restore(space: String, note: PagedPreviewNotebook, viewport: PreviewViewport,
                position: ReadingPosition): ReadingPositionFailure? {
        if (!validId(space) || !valid(position)) return ReadingPositionFailure.INVALID_RECORD
        if (position.spaceId != space || position.documentId != note.documentId) return ReadingPositionFailure.WRONG_DOCUMENT
        if (!layout(viewport)) return ReadingPositionFailure.INVALID_LAYOUT
        if (note.hasActiveStroke || note.hasPendingStroke) return ReadingPositionFailure.INPUT_OWNED
        val target = note.snapshot().findPage(PageId(position.pageId)) ?: return ReadingPositionFailure.MISSING_PAGE
        if (!note.edit(PreviewEdit.SelectPage(target.id.value)).accepted) return ReadingPositionFailure.SESSION_REJECTED
        viewport.configurePage(target.width, target.height)
        viewport.reset()
        val x = viewport.width / 2; val y = viewport.height / 2
        viewport.gesture(x, y, x, y, position.zoom)
        val saved = viewport.toView(position.centerX.coerceIn(0.0, target.width), position.centerY.coerceIn(0.0, target.height))
        viewport.gesture(saved.x, saved.y, x, y, 1.0)
        return null
    }
}

/** One device-local sequence per (workspace, document). Never a content revision. */
internal data class PositionRecord(val sequence: Long, val position: ReadingPosition) {
    fun encode(): String {
        require(sequence > 0 && ReadingPositionRules.valid(position))
        fun id(value: String) = Base64.encode(value.encodeToByteArray())
        val body = with(position) {
            listOf("NCRP1", sequence, id(spaceId), id(documentId), id(pageId),
                centerX.toBits(), centerY.toBits(), zoom.toBits()).joinToString("|")
        }
        return "$body|${checksum(body)}"
    }

    companion object {
        // CRC-32/ISO-HDLC detects accidental damage. It does not authenticate imports.
        private fun checksum(body: String): String {
            var crc = -1
            for (byte in body.encodeToByteArray()) {
                crc = crc xor (byte.toInt() and 255)
                repeat(8) {
                    crc = (crc ushr 1) xor (if (crc and 1 != 0) 0xedb88320.toInt() else 0)
                }
            }
            return crc.inv().toUInt().toString(16).padStart(8, '0')
        }

        fun decode(text: String): PositionRecord? {
            if (text.length !in 1..2048) return null
            val fields = text.split('|', limit = 10)
            if (fields.size != 9 || fields[0] != "NCRP1" || checksum(text.substringBeforeLast('|')) != fields[8]) return null
            return try {
                fun id(index: Int) = Base64.decode(fields[index]).decodeToString(throwOnInvalidSequence = true)
                fun number(index: Int) = Double.fromBits(fields[index].toLong())
                val position = ReadingPosition(id(2), id(3), id(4), number(5), number(6), number(7))
                val record = PositionRecord(fields[1].toLong(), position)
                record.takeIf { it.sequence > 0 && ReadingPositionRules.valid(position) && it.encode() == text }
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: kotlin.text.CharacterCodingException) {
                null
            }
        }

        fun forDocument(space: String, document: String, text: String) = decode(text)?.takeIf {
            it.position.spaceId == space && it.position.documentId == document
        }

        /** Called inside the writer's transaction. Only missing (null) permits first write. */
        fun accepts(space: String, document: String, current: String?, proposed: String): Boolean {
            val next = forDocument(space, document, proposed) ?: return false
            if (current == null) return next.sequence == 1L
            val old = forDocument(space, document, current) ?: return false
            return proposed == current || (old.sequence < Long.MAX_VALUE && next.sequence == old.sequence + 1)
        }
    }
}
