package org.papercraft

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinksTest {
    @Test
    fun opensOnlyWebAndMailLinks() {
        for (ok in listOf("https://youtube.com/watch?v=1", "HTTP://x.org", " mailto:a@b.c ")) assertTrue(ok, isWebOrMailLink(ok))
        for (bad in listOf("javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/a", "content://x/y", "www.x.com", "", "tel:123"))
            assertFalse(bad, isWebOrMailLink(bad))
    }
}
