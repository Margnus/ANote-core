package dev.notecore.app

import android.app.Activity
import android.view.InputDevice
import android.os.SystemClock
import android.view.MotionEvent
import dev.notecore.document.PagedPreviewNotebook
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadOnlyNavigationTest {
    @Test
    fun readOnlyDragChangesViewportOnlyAndKeepsTool() {
        val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val activity = controller.get()
        val note = PagedPreviewNotebook.create("read-only", "Reading", "session")
        val view = InkCanvasView(activity, note, {}, {})
        view.tool = InkTool.LASSO
        try {
            view.refreshPage()
            view.layout(0, 0, 600, 900)
            view.zoomViewport(2.0)
            assertTrue(note.setReadOnly(true))
            val beforeOffset = view.viewport.offsetX to view.viewport.offsetY
            val beforeRoot = note.snapshot()
            val downTime = SystemClock.uptimeMillis()
            val down = touch(MotionEvent.ACTION_DOWN, 300f, 450f, downTime, downTime)
            val move = touch(MotionEvent.ACTION_MOVE, 220f, 390f, downTime, downTime + 16)
            val up = touch(MotionEvent.ACTION_UP, 220f, 390f, downTime, downTime + 32)
            assertTrue(view.dispatchTouchEvent(down))
            assertTrue(view.dispatchTouchEvent(move))
            assertTrue(view.dispatchTouchEvent(up))
            val afterOffset = view.viewport.offsetX to view.viewport.offsetY
            assertNotEquals(beforeOffset, afterOffset)
            assertEquals(0, note.strokeCount)
            assertEquals(beforeRoot, note.snapshot())
            assertEquals(InkTool.LASSO, view.tool)
            assertTrue(note.isReadOnly)
            assertTrue(note.setReadOnly(false))
            assertFalse(note.isReadOnly)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun touch(action: Int, x: Float, y: Float, downTime: Long, eventTime: Long): MotionEvent {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coordinates = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        }
        return MotionEvent.obtain(downTime, eventTime, action, 1, arrayOf(properties), arrayOf(coordinates),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }
}
