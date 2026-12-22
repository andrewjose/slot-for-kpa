package fyi.slot.konkr.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuNativeFormatTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun face(width: Int, height: Int, pixelBytes: Int): ByteArray =
        bytes(width, width shr 8, width shr 16, width shr 24, height, height shr 8, height shr 16, height shr 24) +
            ByteArray(pixelBytes)

    @Test
    fun headerIsLittleEndianAndPixelsBecomeStraightArgb() {
        val got = MenuNativeFormat.parse(
            bytes(2, 0, 0, 0, 1, 0, 0, 0, /* r g b a */ 0xf6, 0xf4, 0xef, 0x80, 0x01, 0x02, 0x03, 0xff),
        )!!
        assertEquals(2, got.width)
        assertEquals(1, got.height)
        assertArrayEquals(intArrayOf(0x80f6f4ef.toInt(), 0xff010203.toInt()), got.argb)
    }

    @Test
    fun aWidthOverOneByteIsRead() {
        val got = MenuNativeFormat.parse(face(300, 2, 300 * 2 * 4))!!
        assertEquals(300, got.width)
        assertEquals(600, got.argb.size)
    }

    @Test
    fun anythingThatIsNotAWholeFaceIsRefused() {
        assertNull(MenuNativeFormat.parse(null))
        assertNull(MenuNativeFormat.parse(bytes(1, 0, 0, 0)))
        assertNull("no pixels", MenuNativeFormat.parse(face(1, 1, 0)))
        assertNull("short", MenuNativeFormat.parse(face(2, 2, 15)))
        assertNull("long", MenuNativeFormat.parse(face(2, 2, 17)))
        assertNull("empty", MenuNativeFormat.parse(face(0, 1, 0)))
        assertNull("negative", MenuNativeFormat.parse(face(-1, 1, 4)))
        // 65536 * 65536 * 4 is 0 in 32 bits.
        assertNull("overflow", MenuNativeFormat.parse(face(65536, 65536, 0)))
    }

    @Test
    fun legendTextJoinsKeyAndWordWithAUnitSeparator() {
        assertEquals("A\u001fSelect", MenuNativeFormat.legendText("A", "Select"))
    }

    @Test
    fun textIsCappedByCharacters() {
        // One character, two UTF-16 units.
        val wide = "\ud83d\ude00"
        assertTrue(MenuNativeFormat.fits(wide.repeat(MenuNativeFormat.MAX_CHARS)))
        assertFalse(MenuNativeFormat.fits("a".repeat(MenuNativeFormat.MAX_CHARS + 1)))
    }
}
