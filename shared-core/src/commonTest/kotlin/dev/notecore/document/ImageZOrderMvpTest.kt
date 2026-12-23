package dev.notecore.document

import dev.notecore.canvas.prototype.PointerPhase
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageZOrderMvpTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun newNotebook(): PagedPreviewNotebook =
        PagedPreviewNotebook.create("doc-img-1", "Image ZOrder MVP", "session-img")

    private fun drawStroke(note: PagedPreviewNotebook) {
        assertTrue(note.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(10.0), doubleArrayOf(10.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
        assertTrue(note.offerRealBatch(PointerPhase.UP, 2000L, doubleArrayOf(80.0), doubleArrayOf(60.0), floatArrayOf(0.5f), longArrayOf(2000L)).admitted)
    }

    @Test
    fun exifOrientation6SwapsDisplayBoundsOnce() {
        val note = newNotebook()
        val imgId = assertNotNull(
            ImageOrderSessionFacade.insertImage(
                notebook = note,
                sha256 = shaA,
                byteCount = 2048L,
                format = ImageFormatKind.JPEG,
                pixelWidth = 200,
                pixelHeight = 100,
                exifOrientation = 6, // 90 deg CW -> display width 100, height 200
                topLeftX = 20.0,
                topLeftY = 30.0,
                maxDisplayWidth = 280.0,
            )
        )
        val img = assertNotNull(ImageOrderSessionFacade.findImage(note, imgId))
        assertTrue(abs((img.bounds.right - img.bounds.left) - 100.0) < 1e-6)
        assertTrue(abs((img.bounds.bottom - img.bounds.top) - 200.0) < 1e-6)
        assertTrue(abs(img.bounds.left - 20.0) < 1e-6)
        assertTrue(abs(img.bounds.top - 30.0) < 1e-6)
        assertEquals(6, img.exifOrientation)
    }

    @Test
    fun moveScaleRotateDeleteAndUndoRedo() {
        val note = newNotebook()
        val imgId = assertNotNull(
            ImageOrderSessionFacade.insertImage(
                note, shaB, 4096L, ImageFormatKind.PNG, 100, 60, 1, 50.0, 40.0
            )
        )
        assertTrue(ImageOrderSessionFacade.moveImage(note, imgId, 30.0, 20.0))
        val moved = assertNotNull(ImageOrderSessionFacade.findImage(note, imgId))
        assertTrue(abs(moved.bounds.left - 80.0) < 1e-6)
        assertTrue(abs(moved.bounds.top - 60.0) < 1e-6)

        assertTrue(ImageOrderSessionFacade.scaleImage(note, imgId, 2.0))
        val scaled = assertNotNull(ImageOrderSessionFacade.findImage(note, imgId))
        assertTrue(abs((scaled.bounds.right - scaled.bounds.left) - 200.0) < 1e-6)

        assertTrue(ImageOrderSessionFacade.rotateImage(note, imgId, 90.0))
        val rotated = assertNotNull(ImageOrderSessionFacade.findImage(note, imgId))
        assertTrue(abs((rotated.bounds.right - rotated.bounds.left) - 120.0) < 1e-6)
        assertTrue(abs((rotated.bounds.bottom - rotated.bounds.top) - 200.0) < 1e-6)

        assertTrue(note.undo()) // undo rotate
        val unrotated = assertNotNull(ImageOrderSessionFacade.findImage(note, imgId))
        assertTrue(abs((unrotated.bounds.right - unrotated.bounds.left) - 200.0) < 1e-6)

        assertTrue(ImageOrderSessionFacade.deleteImage(note, imgId))
        assertNull(ImageOrderSessionFacade.findImage(note, imgId))
        assertTrue(note.undo())
        assertNotNull(ImageOrderSessionFacade.findImage(note, imgId))
    }

    @Test
    fun zOrderBringToFrontSendToBackAndCodecRoundTripAcrossMixedObjects() {
        val note = newNotebook()
        drawStroke(note)
        val strokeId = note.strokeId(0)
        val textId = assertNotNull(TextBoxSessionFacade.createTextBox(note, 20.0, 20.0, text = "标签"))
        val imgId = assertNotNull(
            ImageOrderSessionFacade.insertImage(note, shaA, 1024L, ImageFormatKind.PNG, 120, 80, 1, 10.0, 10.0)
        )

        assertEquals(listOf(strokeId, textId, imgId), ImageOrderSessionFacade.pageDrawOrder(note))

        assertTrue(ImageOrderSessionFacade.sendToBack(note, imgId))
        assertEquals(listOf(imgId, strokeId, textId), ImageOrderSessionFacade.pageDrawOrder(note))

        assertTrue(ImageOrderSessionFacade.bringToFront(note, strokeId))
        assertEquals(listOf(imgId, textId, strokeId), ImageOrderSessionFacade.pageDrawOrder(note))

        // Undo bringToFront restores exact prior draw order.
        assertTrue(note.undo())
        assertEquals(listOf(imgId, strokeId, textId), ImageOrderSessionFacade.pageDrawOrder(note))

        // Encode/decode round-trip preserves strokes + textboxes + images + exact Z-order.
        val encoded = PagedPreviewCodec.encode(note.snapshot())
        assertTrue(encoded.contains("\nI\t"))
        assertTrue(encoded.contains("\nT\t"))
        assertTrue(encoded.contains("\nS\t"))

        val read = PreviewDocumentReader.read(encoded)
        assertNull(read.failure)
        val reopened = PagedPreviewNotebook(assertNotNull(read.root), "session-img-2")
        assertEquals(listOf(imgId, strokeId, textId), ImageOrderSessionFacade.pageDrawOrder(reopened))
        assertEquals(1, reopened.totalStrokeCount)
        assertEquals(shaA, assertNotNull(ImageOrderSessionFacade.findImage(reopened, imgId)).sha256)
        assertEquals("标签", assertNotNull(TextBoxSessionFacade.findTextBox(reopened, textId)).text)
    }

    @Test
    fun hitTestIgnoresEmptyPaperAndReturnsTopmostImage() {
        val note = newNotebook()
        val first = assertNotNull(ImageOrderSessionFacade.insertImage(note, shaA, 512L, ImageFormatKind.PNG, 100, 100, 1, 10.0, 10.0))
        val second = assertNotNull(ImageOrderSessionFacade.insertImage(note, shaB, 512L, ImageFormatKind.JPEG, 100, 100, 1, 50.0, 50.0))

        assertEquals(second, ImageOrderSessionFacade.hitTestImage(note, 70.0, 70.0)?.id)
        assertEquals(first, ImageOrderSessionFacade.hitTestImage(note, 20.0, 20.0)?.id)
        assertNull(ImageOrderSessionFacade.hitTestImage(note, 400.0, 400.0))
    }
}
