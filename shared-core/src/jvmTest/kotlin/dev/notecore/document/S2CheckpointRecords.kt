package dev.notecore.document

import dev.notecore.canvas.prototype.*
import java.io.DataOutputStream
import java.io.File

/** Isolated fixture encoding of a complete canonical root, in draw order. */
internal object S2CheckpointRecords {
    fun write(root: DocumentRoot, file: File) = DataOutputStream(file.outputStream().buffered()).use { out ->
        out.writeBytes("NCS2BIN1")
        out.text(root.id.value); out.writeLong(root.revision); out.text(root.title)
        out.writeInt(root.pageCount)
        for (page in root.pages()) {
            out.text(page.id.value); out.text(page.layerId.value)
            out.writeDouble(page.width); out.writeDouble(page.height)
            out.text(page.paper.name); out.writeLong(page.contentRevision)
        }
        out.writeInt(root.scene.objectCount)
        root.scene.forEachSceneObject { obj ->
            out.writeByte(when (obj) {
                is StrokeObject -> 1
                is ImageSceneObject -> 2
                is TextSceneObject -> 3
                else -> error("Unsupported fixture object")
            })
            out.text(obj.id.value); out.text(obj.layerId.value); out.writeLong(obj.objectRevision)
            with(obj.transform) { for (value in listOf(a, b, c, d, tx, ty)) out.writeDouble(value) }
            when (obj) {
                is StrokeObject -> {
                    with(obj.brush) {
                        out.text(kind.name); out.writeInt(algorithmVersion); out.writeDouble(width); out.writeInt(argb)
                    }
                    out.writeInt(obj.samples.size)
                    with(obj.samples) {
                        for (i in 0 until size) {
                            out.writeDouble(x(i)); out.writeDouble(y(i)); out.writeFloat(pressure(i)); out.writeLong(timeMicros(i))
                        }
                    }
                }
                is ImageSceneObject -> with(obj.original) {
                    out.text(sha256); out.writeLong(byteCount); out.text(format.name)
                    out.writeInt(pixelWidth); out.writeInt(pixelHeight); out.writeInt(exifOrientation)
                }
                is TextSceneObject -> with(obj.payload) {
                    out.text(text); out.writeDouble(width); out.writeDouble(height); out.style(defaultStyle)
                    out.writeInt(runCount)
                    for (i in 0 until runCount) with(run(i)) {
                        out.writeInt(start); out.writeInt(end); out.style(style)
                    }
                }
            }
        }
    }

    private fun DataOutputStream.text(value: String) {
        val bytes = value.encodeToByteArray()
        check(bytes.size <= 4096)
        writeInt(bytes.size); write(bytes)
    }

    private fun DataOutputStream.style(value: TextStyleDraft) {
        writeDouble(value.size); writeInt(value.argb); writeBoolean(value.bold)
        writeBoolean(value.fontRequest != null)
        value.fontRequest?.let { text(it) }
    }
}
