package org.papercraft

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkupTest {
    @Test
    fun signatureScalesToItsLongerSide() {
        val sig = Signature.of(listOf(listOf(Offset(100f, 50f), Offset(300f, 50f)), listOf(Offset(200f, 150f))), pen = 4f)!!
        assertEquals(1f, sig.width)
        assertEquals(0.5f, sig.height)
        assertEquals(0.02f, sig.pen)
        assertEquals(listOf(Offset(0f, 0f), Offset(1f, 0f)), sig.strokes[0])
        assertNull(Signature.of(listOf(emptyList()), 4f))
    }

    @Test
    fun placedSignatureIsCentredAndResizesKeepingItsShape() {
        val sig = Signature.of(listOf(listOf(Offset(0f, 0f), Offset(200f, 100f))), 2f)!!
        val placed = SignatureMark.placed(3, sig, Size(600f, 800f))
        assertEquals(Rect(180f, 340f, 420f, 460f), placed.bounds)
        assertEquals(listOf(Offset(180f, 340f), Offset(420f, 460f)), placed.strokes[0])
        val bigger = placed.resizedTo(Offset(480f, 0f))
        assertEquals(Rect(180f, 340f, 480f, 490f), bigger.bounds)
        assertEquals(SignatureMark.MIN_SIGNATURE, placed.resizedTo(Offset(0f, 0f)).scale)
    }

    @Test
    fun dragsMakeBoxesEitherWay() {
        assertEquals(Rect(10f, 20f, 30f, 40f), markRect(Offset(30f, 20f), Offset(10f, 40f)))
    }

    @Test
    fun textHitsAroundItsBaseline() {
        val box = TextMark(0, Offset(100f, 200f), "Hi", 20f, 0).bounds(30f)
        assertTrue(box.contains(Offset(110f, 190f)))
        assertFalse(box.contains(Offset(110f, 230f)))
    }

    @Test
    fun onlyLatin1CanBeWritten() {
        assertTrue("Café ±½ Ünï".all(::markWritable))
        assertFalse(markWritable('✓'))
        assertFalse(markWritable('Я'))
        assertFalse(markWritable('\n'))
    }
}
