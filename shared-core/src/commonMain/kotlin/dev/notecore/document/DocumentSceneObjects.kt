package dev.notecore.document

import dev.notecore.canvas.prototype.*

/** An immutable source reference and placement. Encoded and decoded bytes belong to the resource owner. */
internal class ImageSceneObject private constructor(
    override val id: ObjectId,
    override val layerId: LayerId,
    val original: OriginalImageRef,
    override val transform: Affine2D,
    override val objectRevision: Long = 1,
) : SceneObject {
    override fun bounds(): BoundsD = transform.mapBounds(
        BoundsD(0.0, 0.0, original.pixelWidth.toDouble(), original.pixelHeight.toDouble()))
    val payloadCharge: Long get() = 128L + original.sha256.length * 2L

    fun copy(
        id: ObjectId = this.id,
        layerId: LayerId = this.layerId,
        original: OriginalImageRef = this.original,
        transform: Affine2D = this.transform,
        objectRevision: Long = this.objectRevision,
    ): ImageSceneObject = ImageSceneObject(id, layerId, original, transform, objectRevision)

    override fun equals(other: Any?): Boolean = this === other || (
        other is ImageSceneObject && id == other.id && layerId == other.layerId &&
            original == other.original && transform == other.transform && objectRevision == other.objectRevision
        )

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + layerId.hashCode()
        result = 31 * result + original.hashCode()
        result = 31 * result + transform.hashCode()
        return 31 * result + objectRevision.hashCode()
    }

    companion object {
        fun fromVerifiedReference(id: ObjectId, layerId: LayerId, revision: Long, original: OriginalImageRef,
            transform: Affine2D,
        ): ImageSceneObject = ImageSceneObject(id, layerId, original, transform, revision)

        fun from(plan: ImageInsertPlan): ImageSceneObject = ImageSceneObject(
            plan.request.objectId, plan.page.layerId, plan.original,
            checkNotNull(plan.decodedToPage(plan.original.pixelWidth, plan.original.pixelHeight, DecodedImageOrientation.SOURCE)),
        )
    }
}

internal class TextSceneObject(
    override val id: ObjectId,
    override val layerId: LayerId,
    val payload: TextPayloadDraft,
    override val transform: Affine2D,
    override val objectRevision: Long = 1,
) : SceneObject {
    override fun bounds(): BoundsD = transform.mapBounds(BoundsD(0.0, 0.0, payload.width, payload.height))
    fun copy(
        id: ObjectId = this.id,
        layerId: LayerId = this.layerId,
        payload: TextPayloadDraft = this.payload,
        transform: Affine2D = this.transform,
        objectRevision: Long = this.objectRevision,
    ): TextSceneObject = TextSceneObject(id, layerId, payload, transform, objectRevision)

    override fun equals(other: Any?): Boolean = this === other || (
        other is TextSceneObject && id == other.id && layerId == other.layerId &&
            payload == other.payload && transform == other.transform && objectRevision == other.objectRevision
        )

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + layerId.hashCode()
        result = 31 * result + payload.hashCode()
        result = 31 * result + transform.hashCode()
        return 31 * result + objectRevision.hashCode()
    }
}

/** C1 fixture/verified resource boundary. Bytes and native image ownership stay in the host. */
object MixedPreviewObjects {
    @Throws(IllegalArgumentException::class)
    fun image(id: ObjectId, layer: LayerId, revision: Long, transform: Affine2D, sha256: String,
        encodedBytes: Long, format: String, width: Int, height: Int, orientation: Int,
    ): SceneObject {
        require(revision == 1L && sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
        require(encodedBytes in 1..(1024L * 1024) && width > 0 && height > 0 &&
            width.toLong() * height <= 4_194_304 && orientation in 1..8)
        val source = OriginalImageRef(sha256, encodedBytes, EncodedImageFormat.valueOf(format), width, height, orientation)
        return ImageSceneObject.fromVerifiedReference(id, layer, revision, source, transform)
    }

    @Throws(IllegalArgumentException::class)
    fun singleStyleText(id: ObjectId, layer: LayerId, revision: Long, transform: Affine2D, text: String,
        width: Double, height: Double, points: Double, argb: Int, bold: Boolean,
    ): SceneObject {
        require(revision == 1L)
        val style = TextStyleDraft(points, argb, bold, null)
        val runs = if (text.isEmpty()) emptyList() else listOf(TextRunDraft(0, text.length, style))
        val payload = requireNotNull(TextPayloadDraft.create(1, text, width, height, style, runs,
            TextPayloadBudget(4096, 1, 16 * 1024)).payload)
        return TextSceneObject(id, layer, payload, transform)
    }
}
