package dev.notecore.document

import dev.notecore.canvas.prototype.Affine2D
import dev.notecore.canvas.prototype.CommandId
import dev.notecore.canvas.prototype.ObjectId
import dev.notecore.canvas.prototype.SceneId

/** Internal single-authority image commands (OBJ-03/05 MVP). */
internal data class UpsertImageObject(
    override val id: CommandId,
    override val documentId: SceneId,
    override val baseRevision: Long,
    val pageId: PageId,
    val objectId: ObjectId,
    val original: OriginalImageRef,
    val transform: Affine2D,
    val expectedObjectRevision: Long?,
) : DocumentCommand

internal data class DeleteImageObject(
    override val id: CommandId,
    override val documentId: SceneId,
    override val baseRevision: Long,
    val pageId: PageId,
    val objectId: ObjectId,
    val expectedObjectRevision: Long,
) : DocumentCommand

internal data class ImageObjectChange(val before: ImageSceneObject?, val after: ImageSceneObject?)

internal fun sameImageContent(left: ImageSceneObject?, right: ImageSceneObject?): Boolean =
    if (left == null || right == null) left == right
    else left.id == right.id && left.layerId == right.layerId &&
        left.original == right.original && left.transform == right.transform
