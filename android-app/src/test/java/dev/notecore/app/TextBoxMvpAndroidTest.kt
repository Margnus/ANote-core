package dev.notecore.app

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.view.MotionEvent
import android.view.inputmethod.BaseInputConnection
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewFailureKind
import dev.notecore.document.TextBoxSessionFacade
import dev.notecore.document.TextBoxStyle
import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class TextBoxMvpAndroidTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(done(), "Timed out waiting for NoteStore")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun closeCleanly(store: NoteStore) {
        assertEquals(StoreRetirementRequest.STARTED, store.beginOwnerRetirement())
        until { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
    }

    @Test
    fun chineseTextBoxSaveReopenAndSingleStepUndo() {
        val dir = Files.createTempDirectory("textbox-mvp-").toFile()
        val first = NoteStore.isolated(context, dir, useSqlite = true)
        try {
            val note = first.create()
            val style = TextBoxStyle(sizePoints = 26.0, argb = 0xffce4d52.toInt(), bold = true, fontRequest = "MissingFontX")
            val textId = assertNotNull(
                TextBoxSessionFacade.createTextBox(note, 36.0, 48.0, 260.0, 96.0, "中文测试笔记", style)
            )
            var saved = false
            assertTrue(first.save(note.captureRecovery()) { _, failure ->
                assertNull(failure); saved = true
            })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }

            assertTrue(note.undo())
            assertNull(TextBoxSessionFacade.findTextBox(note, textId))
            assertTrue(note.redo())
            assertEquals("中文测试笔记", assertNotNull(TextBoxSessionFacade.findTextBox(note, textId)).text)

            // Redo produced a new root revision; save again before releasing the active editor.
            saved = false
            assertTrue(first.save(note.captureRecovery()) { _, failure ->
                assertNull(failure); saved = true
            })
            until { saved && first.ownerRetirementStatus().pendingWrites == 0 }

            assertTrue(first.releaseActive(note))
            closeCleanly(first)

            val second = NoteStore.isolated(context, dir, useSqlite = true)
            try {
                var reopened: OpenedDocument? = null
                second.open(note.documentId) { doc, failure ->
                    assertNull(failure); reopened = doc
                }
                until { reopened != null }
                val adopted = second.adopt(assertNotNull(reopened))
                val box = assertNotNull(TextBoxSessionFacade.findTextBox(adopted, textId, setOf("sans-serif")))
                assertEquals("中文测试笔记", box.text)
                assertEquals(26.0, box.style.sizePoints)
                assertEquals(0xffce4d52.toInt(), box.style.argb)
                assertTrue(box.style.bold)
                assertEquals("MissingFontX", box.style.fontRequest)
                assertTrue(box.resolvedFont.substituted)
                assertNotNull(box.resolvedFont.notice)
                assertTrue(second.releaseActive(adopted))
            } finally {
                closeCleanly(second)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun overlayRejectsUnconfirmedImeCompositionAndCanvasEnforcesGestureMutex() {
        val note = PagedPreviewNotebook.create("doc-ime", "IME Test", "session-ime")
        val id = assertNotNull(TextBoxSessionFacade.createTextBox(note, 20.0, 20.0, text = "已确认"))
        val box = assertNotNull(TextBoxSessionFacade.findTextBox(note, id))

        var rejectedDueToIme = false
        val overlay = TextBoxOverlayView(
            context = context,
            onCommit = { boxId, text, style, confirmed ->
                val ok = TextBoxSessionFacade.updateTextBox(note, boxId, text, style, box.x, box.y, box.width, box.height, confirmed)
                if (!ok && note.lastFailure?.kind == PreviewFailureKind.INVALID_INPUT) rejectedDueToIme = true
                ok
            },
            onDelete = { TextBoxSessionFacade.deleteTextBox(note, it) },
            onClosed = {},
        )
        overlay.openFor(box)
        overlay.editor.setText("zhongwen")
        BaseInputConnection.setComposingSpans(overlay.editor.text)
        assertFalse(overlay.isCompositionConfirmed())
        assertFalse(overlay.commitCurrent(forceFinish = false))
        assertTrue(rejectedDueToIme)
        assertEquals("已确认", assertNotNull(TextBoxSessionFacade.findTextBox(note, id)).text)

        // Gesture mutex: canvas touch closes/commits instead of creating an ink stroke while editingTextBoxId is set.
        val canvas = InkCanvasView(context, note, {}, {})
        canvas.layout(0, 0, 800, 1200)
        canvas.editingTextBoxId = id
        var tapReceived = false
        canvas.onTextBoxTap = { _, _, _ -> tapReceived = true }
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200f, 300f, 0)
        val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 200f, 300f, 0)
        try {
            assertTrue(canvas.onTouchEvent(down))
            assertTrue(canvas.onTouchEvent(up))
        } finally {
            down.recycle()
            up.recycle()
        }
        assertTrue(tapReceived)
        assertEquals(0, note.totalStrokeCount)
        assertFalse(note.hasActiveStroke)
    }
}
