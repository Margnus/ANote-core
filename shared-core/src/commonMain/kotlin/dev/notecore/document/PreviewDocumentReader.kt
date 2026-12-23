package dev.notecore.document

import dev.notecore.canvas.prototype.BrushKind
import dev.notecore.canvas.prototype.BrushSpec
import dev.notecore.canvas.prototype.Affine2D
import dev.notecore.canvas.prototype.StrokeObject
import kotlin.math.abs

/** Unfrozen preview capability boundary, not the canonical format's complete support matrix. */
enum class PreviewReadFailure { CHARACTER_CAPACITY, INVALID_OR_UNSUPPORTED_FORMAT, UNSUPPORTED_PREVIEW_CONTENT }

class PreviewDocumentRead internal constructor(val root: DocumentRoot?, val failure: PreviewReadFailure?)

/** Pure synchronous validation over the original codec/root. No IO, mutable owner or callback.
 * Invalid interchange is a typed refusal; platform IO/owner/programmer failures are not caught here.
 */
object PreviewDocumentReader {
    internal fun supportedBrush(brush: BrushSpec): Boolean = brush.algorithmVersion == 1 &&
        (brush.kind == BrushKind.MONOLINE || brush.kind == BrushKind.HIGHLIGHTER)
    private fun supportedCoefficient(value: Double) = value.isFinite() && abs(value) <= 1e12
    fun read(text: String): PreviewDocumentRead {
        if (text.length > PagedPreviewCodec.MAX_CHARACTERS)
            return PreviewDocumentRead(null, PreviewReadFailure.CHARACTER_CAPACITY)
        val root = try { PagedPreviewCodec.decode(text) }
            catch (_: IllegalArgumentException) { return PreviewDocumentRead(null, PreviewReadFailure.INVALID_OR_UNSUPPORTED_FORMAT) }
        return accept(root)
    }
    /** Also gates already-retained immutable roots at the original host's adoption boundary. */
    fun accept(root: DocumentRoot): PreviewDocumentRead {
        try { PagedPreviewCodec.retainedByteCharge(root) }
        catch (_: IllegalArgumentException) { return PreviewDocumentRead(null, PreviewReadFailure.INVALID_OR_UNSUPPORTED_FORMAT) }
        var supported = true
        root.scene.forEachSceneObject { obj ->
            val m = obj.transform
            if (!supportedCoefficient(m.a) || !supportedCoefficient(m.b) || !supportedCoefficient(m.c) ||
                !supportedCoefficient(m.d) || !supportedCoefficient(m.tx) || !supportedCoefficient(m.ty) ||
                Affine2D(m.a.toFloat().toDouble(), m.b.toFloat().toDouble(),
                    m.c.toFloat().toDouble(), m.d.toFloat().toDouble(),
                    m.tx.toFloat().toDouble(), m.ty.toFloat().toDouble()).hasInverse().not()) {
                supported = false
                return@forEachSceneObject
            }
            when (obj) {
                is StrokeObject -> {
                    if (!supportedBrush(obj.brush) || obj.brush.width.toFloat() / 2f <= 0f) {
                        supported = false
                    }
                }
                is TextSceneObject -> {
                    val p = obj.payload
                    if (!p.width.isFinite() || !p.height.isFinite() ||
                        p.width !in 1.0..14_400.0 || p.height !in 1.0..14_400.0 ||
                        !TextPayloadDraft.validStyle(p.defaultStyle)
                    ) {
                        supported = false
                    }
                }
                is ImageSceneObject -> {
                    val o = obj.original
                    if (o.sha256.length != 64 || !o.sha256.all { it in '0'..'9' || it in 'a'..'f' } ||
                        o.byteCount <= 0L || o.pixelWidth <= 0 || o.pixelHeight <= 0 || o.exifOrientation !in 1..8
                    ) {
                        supported = false
                    }
                }
                else -> supported = false
            }
        }
        return if (supported) PreviewDocumentRead(root, null)
            else PreviewDocumentRead(null, PreviewReadFailure.UNSUPPORTED_PREVIEW_CONTENT)
    }
}
