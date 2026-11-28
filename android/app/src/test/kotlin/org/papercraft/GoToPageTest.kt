package org.papercraft

import org.junit.Assert.assertEquals
import org.junit.Test

class GoToPageTest {
    @Test
    fun takesOnlyPagesInRange() {
        assertEquals(1, pageNumber("1", 12))
        assertEquals(12, pageNumber(" 12 ", 12))
        assertEquals(null, pageNumber("13", 12))
        assertEquals(null, pageNumber("0", 12))
        assertEquals(null, pageNumber("", 12))
        assertEquals(null, pageNumber("abc", 12))
        assertEquals(null, pageNumber("99999999999", 12))
    }
}
