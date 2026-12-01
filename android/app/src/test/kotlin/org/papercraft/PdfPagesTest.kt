package org.papercraft

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfPagesTest {
    private val pages = listOf(1, 2, 3, 4, 5, 6)

    @Test
    fun nudgesSelectedRunsOnePlace() {
        assertEquals(listOf(1, 3, 4, 2, 5, 6), pages.nudged(later = false) { it in setOf(3, 4) })
        assertEquals(listOf(1, 2, 5, 3, 4, 6), pages.nudged(later = true) { it in setOf(3, 4) })
        assertEquals(listOf(2, 1, 4, 3, 6, 5), pages.nudged(later = false) { it % 2 == 0 })
    }

    @Test
    fun runsAtTheEndStayPut() {
        assertEquals(listOf(1, 2, 4, 3, 5, 6), pages.nudged(later = false) { it in setOf(1, 2, 4) })
        assertEquals(pages, pages.nudged(later = true) { it >= 5 })
        assertEquals(pages, pages.nudged(later = true) { true })
    }
}
