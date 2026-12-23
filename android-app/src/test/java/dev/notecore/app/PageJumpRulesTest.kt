package dev.notecore.app

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class PageJumpRulesTest {
    @Test
    fun acceptsOneBasedPageNumbersAndTrimsWhitespace() {
        assertEquals(0, PageJumpRules.index("1", 3))
        assertEquals(2, PageJumpRules.index(" 3 ", 3))
        assertEquals(0, PageJumpRules.index("1", 1))
    }

    @Test
    fun rejectsOutOfRangeMalformedAndEmptyInput() {
        assertNull(PageJumpRules.index("0", 3))
        assertNull(PageJumpRules.index("4", 3))
        assertNull(PageJumpRules.index("-1", 3))
        assertNull(PageJumpRules.index("abc", 3))
        assertNull(PageJumpRules.index("1.5", 3))
        assertNull(PageJumpRules.index(null, 3))
        assertNull(PageJumpRules.index(" ", 3))
        assertNull(PageJumpRules.index("1", 0))
    }
}
