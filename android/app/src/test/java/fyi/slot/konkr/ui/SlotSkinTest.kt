package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotSkinTest {
    @Test
    fun swapTradesOnlyTheAAndBKeycaps() {
        assertEquals("A", SlotSkin.cap("A", false))
        assertEquals("B", SlotSkin.cap("B", false))
        assertEquals("B", SlotSkin.cap("A", true))
        assertEquals("A", SlotSkin.cap("B", true))
        assertEquals("A", SlotSkin.cap("b", true))
        for (key in listOf("X", "Y", "START", "L1 R1")) assertEquals(key, SlotSkin.cap(key, true))
    }

    @Test
    fun theLegendTextCarriesTheSwappedKeycap() {
        assertEquals("B\u001fSelect", MenuNativeFormat.legendText(SlotSkin.cap("A", true), "Select"))
    }

    @Test
    fun theBarGlidesAsTheShelfsAndArrives() {
        // One 60 Hz frame covers 1 - exp(-0.4) of the way.
        assertEquals(32.97f, SlotSkin.glide(0f, 100f, 1f / 60f), .01f)
        var y = 0f
        repeat(20) { y = SlotSkin.glide(y, 52f, 1f / 60f) }
        assertEquals(52f, y, 0f)
        assertEquals(10f, SlotSkin.glide(10f, 90f, 0f), 0f)
        assertEquals(10f, SlotSkin.glide(10f, 90f, -1f), 0f)
    }

    @Test
    fun onlySlotsFontTextIsDrawnNative() {
        for (text in listOf("REFRESH LIBRARY", "Pok\u00e9mon (USA).gba", "LINK \u2014 SHARE", "WAIT\u2026"))
            assertTrue(text, SlotSkin.drawable(text))
        for (text in listOf("", "  ", "A\nB", "\u30dd\u30b1\u30e2\u30f3", "A \u2192 B", "A\tB"))
            assertFalse(text, SlotSkin.drawable(text))
    }

    @Test
    fun aLineNearTheCanvasWidthStaysAndroidText() {
        assertTrue(SlotSkin.fitsCanvas(700f, 720f))
        assertTrue(SlotSkin.fitsCanvas(704f, 720f))
        assertFalse(SlotSkin.fitsCanvas(705f, 720f))
        assertFalse(SlotSkin.fitsCanvas(470f, 480f))
    }

    @Test
    fun aFaceShrinksOnlyWhenItWouldOverflow() {
        assertEquals(.79f, SlotSkin.faceSize(300f, 650f), 0f)
        assertEquals(.5f, SlotSkin.faceSize(600f, 300f), 1e-6f)
        assertEquals(.79f, SlotSkin.faceSize(0f, 300f), 0f)
        assertEquals(0f, SlotSkin.faceSize(100f, -5f), 0f)
    }

    @Test
    fun onlyAKeyPressedOnThisPageRepeats() {
        // Already down when the page opened: its repeats do nothing.
        assertEquals(0 to false, SlotSkin.repeat(0, 20, 3))
        assertEquals(20 to true, SlotSkin.repeat(0, 20, 0))
        assertEquals(20 to true, SlotSkin.repeat(20, 20, 1))
        assertEquals(20 to false, SlotSkin.repeat(20, 19, 1))
    }

    private fun fit(room: Float, vararg widths: Float) = SlotSkin.legendFit(widths.toList(), room)

    @Test
    fun aLegendThatFitsKeepsItsGapAndSize() {
        assertEquals(36f to 1f, fit(464f, 100f, 100f, 100f))
        assertEquals(36f to 1f, fit(408f, 100f, 100f, 100f, 0f))
    }

    @Test
    fun aTightLegendClosesUpFirst() {
        assertEquals(20f to 1f, fit(460f, 100f, 100f, 100f, 100f))
        assertEquals(12f to 1f, fit(436f, 100f, 100f, 100f, 100f))
    }

    @Test
    fun aVeryTightLegendShrinksAndStaysInTheRoom() {
        val widths = listOf(150f, 150f, 150f, 150f)
        val (gap, scale) = SlotSkin.legendFit(widths, 464f)
        assertEquals(12f, gap, 0f)
        assertTrue(scale < 1f)
        assertTrue(widths.sum() * scale + 3 * gap <= 464.001f)
        assertEquals(0f, SlotSkin.legendFit(widths, 10f).second, 0f)
    }

    @Test
    fun aLegendOfOneOrNone() {
        assertEquals(36f to 1f, fit(464f, 100f))
        assertEquals(36f to .5f, fit(200f, 400f))
        assertEquals(36f to 1f, fit(464f))
    }
}
