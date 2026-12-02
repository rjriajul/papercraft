package org.papercraft

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.papercraft.core.CropMargins

class CropJpgTest {
    @Test
    fun pageRangeReadsListsAndSpans() {
        assertEquals(listOf(0, 1, 2, 4), pageRange("1-3, 5", 12))
        assertEquals(listOf(1, 2, 3), pageRange(" 4,2–3,3 ", 12))
        assertEquals(listOf(11), pageRange("12", 12))
        assertNull(pageRange("13", 12))
        assertNull(pageRange("0-2", 12))
        assertNull(pageRange("5-3", 12))
        assertNull(pageRange("1-2-3", 12))
        assertNull(pageRange("abc", 12))
        assertNull(pageRange(" , ", 12))
    }

    @Test
    fun freeNameNeverReusesATakenName() {
        assertEquals("Doc-01.jpg", freeName("Doc-01.jpg", setOf("Doc-02.jpg")))
        assertEquals("Doc-01 (2).jpg", freeName("Doc-01.jpg", setOf("doc-01.JPG")))
        assertEquals("Doc-01 (3).jpg", freeName("Doc-01.jpg", setOf("Doc-01.jpg", "Doc-01 (2).jpg")))
    }

    @Test
    fun draggingMovesOnlyItsSidesAndKeepsSomePage() {
        val none = CropMargins(0f, 0f, 0f, 0f)
        val corner = CropHandle(left = true, top = true, right = false, bottom = false)
        assertEquals(CropMargins(0.1f, 0.2f, 0f, 0f), dragged(none, corner, 0.1f, 0.2f))
        val right = CropHandle(left = false, top = false, right = true, bottom = false)
        assertEquals(CropMargins(0f, 0f, 0.25f, 0f), dragged(none, right, -0.25f, 0.4f))
        // Past the far side, past the page's edge.
        assertEquals(1f - MIN_KEPT - 0.25f, dragged(CropMargins(0f, 0f, 0.25f, 0f), corner, 2f, 0f).left, 1e-6f)
        assertEquals(0f, dragged(none, corner, -1f, -1f).top)
    }

    @Test
    fun contentMarginsFindTheInkAndKeepAPad() {
        val (w, h) = 100 to 50
        val white = 0xFFFFFFFF.toInt()
        val pixels = IntArray(w * h) { white }
        assertNull(contentMargins(pixels, w, h, 2))
        // Ink from x 20..69, y 10..29, plus a near-white speck that doesn't count.
        for (y in 10..29) for (x in 20..69) pixels[y * w + x] = 0xFF202020.toInt()
        pixels[45 * w + 95] = 0xFFF0F0F0.toInt()
        val m = contentMargins(pixels, w, h, 2)!!
        assertEquals(0.18f, m.left, 1e-6f)
        assertEquals(8f / h, m.top, 1e-6f)
        assertEquals(0.28f, m.right, 1e-6f)
        assertEquals(18f / h, m.bottom, 1e-6f)
    }
}
