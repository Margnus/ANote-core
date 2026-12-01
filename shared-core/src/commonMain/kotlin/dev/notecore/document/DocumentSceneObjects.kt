package dev.notecore.document

import dev.notecore.canvas.prototype.*

/** An immutable source reference and placement. Encoded and decoded bytes belong to the resource owner. */
internal class ImageSceneObject private constructor(
    override val id: ObjectId,
    override val layerId: LayerId,
    val original: OriginalImageRef,
    override val transform: Affine2D,
) : SceneObject {
    override val objectRevision: Long get() = 1
    override fun bounds(): BoundsD = transform.mapBounds(
        BoundsD(0.0, 0.0, original.pixelWidth.toDouble(), original.pixelHeight.toDouble()))
    val payloadCharge: Long get() = 128L + original.sha256.length * 2L

    companion object {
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
) : SceneObject {
    override val objectRevision: Long get() = 1
    override fun bounds(): BoundsD = transform.mapBounds(BoundsD(0.0, 0.0, payload.width, payload.height))
}
