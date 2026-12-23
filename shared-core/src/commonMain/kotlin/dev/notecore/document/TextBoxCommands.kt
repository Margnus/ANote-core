package dev.notecore.document

import dev.notecore.canvas.prototype.Affine2D
import dev.notecore.canvas.prototype.CommandId
import dev.notecore.canvas.prototype.ObjectId
import dev.notecore.canvas.prototype.SceneId

/** Internal single-authority textbox commands (OBJ-01/02 MVP). */
internal data class UpsertTextBox(
    override val id: CommandId,
    override val documentId: SceneId,
    override val baseRevision: Long,
    val pageId: PageId,
    val objectId: ObjectId,
    val payload: TextPayloadDraft,
    val transform: Affine2D,
    val expectedObjectRevision: Long?,
) : DocumentCommand

internal data class DeleteTextBox(
    override val id: CommandId,
    override val documentId: SceneId,
    override val baseRevision: Long,
    val pageId: PageId,
    val objectId: ObjectId,
    val expectedObjectRevision: Long,
) : DocumentCommand

internal data class TextObjectChange(val before: TextSceneObject?, val after: TextSceneObject?)

internal fun sameTextContent(left: TextSceneObject?, right: TextSceneObject?): Boolean =
    if (left == null || right == null) left == right
    else left.id == right.id && left.layerId == right.layerId &&
        left.payload == right.payload && left.transform == right.transform
