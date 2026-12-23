package dev.notecore.app

import android.app.Activity
import android.widget.LinearLayout
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewEdit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PageDragReorderTest {
    private val ids = listOf("a", "b", "c", "d")

    @Test
    fun forwardDropMovesAfterTarget() {
        assertEquals(PageDragMove("a", "d"), PageDragReorder.plan(ids, "a", "c"))
        assertEquals(PageDragMove("a", null), PageDragReorder.plan(ids, "a", "d"))
    }

    @Test
    fun backwardDropMovesBeforeTarget() {
        assertEquals(PageDragMove("d", "b"), PageDragReorder.plan(ids, "d", "b"))
        assertEquals(PageDragMove("b", "a"), PageDragReorder.plan(ids, "b", "a"))
    }

    @Test
    fun sameOrUnknownTargetIsNoOp() {
        assertNull(PageDragReorder.plan(ids, "b", "b"))
        assertNull(PageDragReorder.plan(ids, "missing", "b"))
        assertNull(PageDragReorder.plan(ids, "a", "missing"))
    }

    @Test
    fun reorderKeepsDraggedPageSelectedByStableId() {
        val note = PagedPreviewNotebook.create("page-drag", "Pages", "session")
        repeat(2) { assertTrue(note.insertPage()) }
        val pages = note.snapshot().pages().map { it.id.value }
        val move = requireNotNull(PageDragReorder.plan(pages, pages[0], pages[2]))
        assertTrue(note.edit(PreviewEdit.SelectPage(move.sourceId)).accepted)
        assertTrue(note.edit(PreviewEdit.MovePage(move.beforePageId)).accepted)
        assertEquals(pages[0], note.currentPageId.value)
        assertEquals(listOf(pages[1], pages[2], pages[0]), note.snapshot().pages().map { it.id.value })
    }

    @Test
    fun thumbnailStripRendersEveryPageAndSelectsById() {
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        val activity = controller.get()
        val selected = mutableListOf<String>()
        val container = LinearLayout(activity)
        val strip = PageThumbnailStrip(activity, container, { selected.add(it) }, { _, _ -> })
        val note = PagedPreviewNotebook.create("page-thumbs", "Pages", "session")
        repeat(2) { assertTrue(note.insertPage()) }
        try {
            strip.render(note)
            assertEquals(3, container.childCount)
            val first = container.getChildAt(0) as LinearLayout
            val thumbnail = first.getChildAt(0)
            assertTrue(thumbnail.contentDescription.contains("第 1 页"))
            thumbnail.performClick()
            assertEquals(note.snapshot().pages()[0].id.value, selected.single())
        } finally {
            controller.destroy()
        }
    }
}
