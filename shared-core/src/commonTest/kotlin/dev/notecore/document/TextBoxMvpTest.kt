package dev.notecore.document

import dev.notecore.canvas.prototype.PointerPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextBoxMvpTest {
    private fun newNotebook(): PagedPreviewNotebook =
        PagedPreviewNotebook.create("doc-text-1", "Text MVP", "session-1")

    private fun drawStroke(notebook: PagedPreviewNotebook) {
        assertTrue(notebook.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(10.0), doubleArrayOf(10.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
        assertTrue(notebook.offerRealBatch(PointerPhase.UP, 2000L, doubleArrayOf(50.0), doubleArrayOf(40.0), floatArrayOf(0.5f), longArrayOf(2000L)).admitted)
    }

    @Test
    fun createEditMoveDeleteWithUndoRedoAndChineseEmoji() {
        val note = newNotebook()
        val sample = "中文测试笔记\n第二行😀"
        val style = TextBoxStyle(sizePoints = 26.0, argb = 0xffce4d52.toInt(), bold = true, fontRequest = "CustomMissingFont")

        val id = assertNotNull(TextBoxSessionFacade.createTextBox(note, 40.0, 60.0, 240.0, 90.0, sample, style))
        val created = assertNotNull(TextBoxSessionFacade.findTextBox(note, id, setOf("Noto Sans")))
        assertEquals(sample, created.text)
        assertEquals(style, created.style)
        assertTrue(created.resolvedFont.substituted)
        assertEquals("CustomMissingFont", created.resolvedFont.requested)
        assertNotNull(created.resolvedFont.notice)

        // Move
        assertTrue(TextBoxSessionFacade.moveTextBox(note, id, 120.0, 150.0))
        val moved = assertNotNull(TextBoxSessionFacade.findTextBox(note, id))
        assertEquals(120.0, moved.x)
        assertEquals(150.0, moved.y)

        // Undo move in one step
        assertTrue(note.undo())
        assertEquals(40.0, assertNotNull(TextBoxSessionFacade.findTextBox(note, id)).x)

        // Redo move
        assertTrue(note.redo())
        assertEquals(120.0, assertNotNull(TextBoxSessionFacade.findTextBox(note, id)).x)

        // Delete & undo delete restores exact content + style + position
        assertTrue(TextBoxSessionFacade.deleteTextBox(note, id))
        assertNull(TextBoxSessionFacade.findTextBox(note, id))
        assertTrue(note.undo())
        val restored = assertNotNull(TextBoxSessionFacade.findTextBox(note, id))
        assertEquals(sample, restored.text)
        assertEquals(120.0, restored.x)
        assertEquals("CustomMissingFont", restored.style.fontRequest)
    }

    @Test
    fun rejectsUnconfirmedImeCompositionReadOnlyAndActiveStroke() {
        val note = newNotebook()
        assertNull(TextBoxSessionFacade.createTextBox(note, 10.0, 10.0, text = "pin", compositionConfirmed = false))
        assertEquals(PreviewFailureKind.INVALID_INPUT, note.lastFailure?.kind)

        val id = assertNotNull(TextBoxSessionFacade.createTextBox(note, 10.0, 10.0, text = "初始"))
        assertFalse(
            TextBoxSessionFacade.updateTextBox(
                note, id, "zhongwen", TextBoxStyle(), 10.0, 10.0, 220.0, 72.0, compositionConfirmed = false
            )
        )
        assertEquals("初始", assertNotNull(TextBoxSessionFacade.findTextBox(note, id)).text)

        // Read-only rejects mutations
        assertTrue(note.setReadOnly(true))
        assertFalse(TextBoxSessionFacade.deleteTextBox(note, id))
        assertEquals(PreviewFailureKind.READ_ONLY, note.lastFailure?.kind)
        assertTrue(note.setReadOnly(false))

        // Active stroke mutex rejects textbox creation
        assertTrue(note.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(5.0), doubleArrayOf(5.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
        assertNull(TextBoxSessionFacade.createTextBox(note, 100.0, 100.0, text = "冲突"))
        assertEquals(PreviewFailureKind.ACTIVE_STROKE, note.lastFailure?.kind)
        note.cancelStroke()
    }

    @Test
    fun codecRoundTripPreservesStrokesTextBoxesChunkingAndOrder() {
        val note = newNotebook()
        drawStroke(note)
        val longChinese = ("混排测试😀".repeat(80)) // > 400 UTF-16 units -> spans multiple TC chunks across surrogate safety boundaries
        val style = TextBoxStyle(sizePoints = 22.0, argb = 0xff3568be.toInt(), bold = false, fontRequest = "Source Han Serif")
        val textId = assertNotNull(TextBoxSessionFacade.createTextBox(note, 30.0, 40.0, 300.0, 120.0, longChinese, style))
        drawStroke(note)

        assertEquals(2, note.totalStrokeCount)
        val encoded = PagedPreviewCodec.encode(note.snapshot())
        assertTrue(encoded.contains("\nT\t"))
        assertTrue(encoded.contains("\nTC\t"))
        assertTrue(encoded.contains("\nTR\t"))

        val readResult = PreviewDocumentReader.read(encoded)
        assertNull(readResult.failure)
        val decoded = assertNotNull(readResult.root)
        assertEquals(3, decoded.scene.objectCount)

        val orderBefore = note.snapshot().scene.sceneObjects().map { it.id.value }
        val orderAfter = decoded.scene.sceneObjects().map { it.id.value }
        assertEquals(orderBefore, orderAfter)

        val reopened = PagedPreviewNotebook(decoded, "session-2")
        assertEquals(2, reopened.totalStrokeCount)
        val box = assertNotNull(TextBoxSessionFacade.findTextBox(reopened, textId, setOf("Arial")))
        assertEquals(longChinese, box.text)
        assertEquals("Source Han Serif", box.style.fontRequest)
        assertTrue(box.resolvedFont.substituted)
        assertEquals(30.0, box.x)
        assertEquals(40.0, box.y)
    }

    @Test
    fun strokeOnlyDocumentEncodingRemainsBackwardCompatible() {
        val note = newNotebook()
        drawStroke(note)
        val encoded = PagedPreviewCodec.encode(note.snapshot())
        assertTrue(encoded.startsWith("NCPREVIEW\t2\n"))
        assertFalse(encoded.contains("\nT\t"))
        assertNull(PreviewDocumentReader.read(encoded).failure)
    }

    @Test
    fun hitTestReturnsTopmostTextBox() {
        val note = newNotebook()
        val bottom = assertNotNull(TextBoxSessionFacade.createTextBox(note, 10.0, 10.0, 100.0, 100.0, "底"))
        val top = assertNotNull(TextBoxSessionFacade.createTextBox(note, 50.0, 50.0, 100.0, 100.0, "顶"))

        assertEquals(top, TextBoxSessionFacade.hitTestTextBox(note, 70.0, 70.0)?.id)
        assertEquals(bottom, TextBoxSessionFacade.hitTestTextBox(note, 20.0, 20.0)?.id)
        assertNull(TextBoxSessionFacade.hitTestTextBox(note, 300.0, 300.0))
    }
}
