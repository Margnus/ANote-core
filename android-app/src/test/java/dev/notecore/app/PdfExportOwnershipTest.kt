package dev.notecore.app

import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class PdfExportOwnershipTest {
    @Test
    fun rejectsOverlappingExportsAndDuplicateCompletion() {
        val ownership = PdfExportOwnership()
        val first = requireNotNull(ownership.begin())
        assertTrue(ownership.inProgress)
        assertNull(ownership.begin())
        assertTrue(ownership.isActive(first))

        assertTrue(ownership.finish(first))
        assertFalse(ownership.inProgress)
        assertFalse(ownership.isActive(first))
        assertFalse(ownership.finish(first))

        val second = requireNotNull(ownership.begin())
        assertNotEquals(first, second)
        assertFalse(ownership.isActive(first))
        assertFalse(ownership.finish(first))
        assertTrue(ownership.inProgress)
        assertTrue(ownership.isActive(second))
        assertTrue(ownership.finish(second))
        assertFalse(ownership.inProgress)
    }

    @Test
    fun destroyInvalidatesWorkerAndLateMainCallback() {
        val ownership = PdfExportOwnership()
        val token = requireNotNull(ownership.begin())

        ownership.destroy()

        assertFalse(ownership.inProgress)
        assertFalse(ownership.isActive(token))
        assertFalse(ownership.finish(token))
        assertNull(ownership.begin())
    }
}
