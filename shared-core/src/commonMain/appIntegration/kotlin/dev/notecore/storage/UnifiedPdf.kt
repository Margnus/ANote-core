package dev.notecore.storage

import kotlin.io.encoding.Base64

/** Measurements from the platform's streaming digest and PDF decoder, never from metadata. */
data class PdfInspection(val sha256: String, val bytes: Long, val pages: Int)

data class PdfMetadata(
    val id: String, val title: String, val sha256: String, val bytes: Long,
    val pages: Int, val importedAt: Long
) {
    init {
        require(id.isNotBlank() && '\n' !in id && '\r' !in id && title.isNotBlank())
        require(isValidSha256Hex(sha256) && bytes > 0 && pages > 0 && importedAt >= 0)
    }

    fun verify(actual: PdfInspection) {
        require(actual == PdfInspection(sha256, bytes, pages)) { "PDF source mismatch" }
    }

    internal fun entry(workspace: String) = ManifestEntry(0, workspace, sha256, bytes, ResourceRole.PDF_SOURCE)
}

/** Platform codec must parse the exact JSON, including geometry, and reject foreign or duplicate pages. */
fun interface PdfAnnotationValidator {
    fun validate(metadata: PdfMetadata, json: String)
}

/** UTF-8, seven LF-terminated fields followed by the complete v1 annotation JSON. */
data class PdfCheckpoint(val metadata: PdfMetadata, val annotations: String) {
    internal fun encode(): ByteArray = with(metadata) {
        listOf("NCPDF1", id, sha256, bytes, pages, importedAt, Base64.encode(title.encodeToByteArray()), annotations)
            .joinToString("\n").encodeToByteArray()
    }

    companion object {
        internal fun decode(body: ByteArray): PdfCheckpoint {
            val f = body.decodeToString(throwOnInvalidSequence = true).split('\n', limit = 8)
            require(f.size == 8 && f[0] == "NCPDF1")
            val title = Base64.decode(f[6]).decodeToString(throwOnInvalidSequence = true)
            return PdfCheckpoint(PdfMetadata(f[1], title, f[2], f[3].toLong(), f[4].toInt(), f[5].toLong()), f[7])
        }
    }
}

data class StoredPdf(val checkpoint: PdfCheckpoint, val revision: Long)
