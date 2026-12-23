package dev.notecore.app

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class PageSizePresetsTest {
    @Test
    fun a4OrientationMatchesSharedTemplateConvention() {
        assertEquals(595.0 to 842.0, PageSizePresets.a4(false))
        assertEquals(842.0 to 595.0, PageSizePresets.a4(true))
    }

    @Test
    fun screenRatioUsesShortEdgeAndIgnoresDensityScale() {
        for ((width, height) in listOf(1080.0 to 1920.0, 1920.0 to 1080.0, 1000.0 to 1000.0)) {
            val size = requireNotNull(PageSizePresets.screen(width, height))
            val scaled = requireNotNull(PageSizePresets.screen(width * 2, height * 2))
            assertEquals(size, scaled)
            assertEquals(595.0, minOf(size.first, size.second))
            assertEquals(width / height, size.first / size.second, 1e-12)
        }
        assertEquals(595.0 to 595.0, PageSizePresets.screen(Double.MAX_VALUE, Double.MAX_VALUE))
    }

    @Test
    fun invalidAndExtremeViewportsAreRejected() {
        assertNull(PageSizePresets.screen(0.0, 100.0))
        assertNull(PageSizePresets.screen(100.0, -1.0))
        assertNull(PageSizePresets.screen(Double.NaN, 100.0))
        assertNull(PageSizePresets.screen(1.0, 100.0))
    }
}
