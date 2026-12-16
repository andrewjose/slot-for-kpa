package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class N64HeaderTest {
    /** A .z64-order header with the given title and country byte. */
    private fun z64(title: String, country: Char): ByteArray {
        val h = ByteArray(0x40)
        h[0] = 0x80.toByte(); h[1] = 0x37; h[2] = 0x12; h[3] = 0x40
        title.padEnd(20).toByteArray(Charsets.ISO_8859_1).copyInto(h, 0x20)
        h[0x3E] = country.code.toByte()
        return h
    }

    private fun v64(z: ByteArray) = ByteArray(z.size) { z[it xor 1] }
    private fun n64(z: ByteArray) = ByteArray(z.size) { z[(it and 3.inv()) + 3 - (it and 3)] }

    @Test fun countryByteInAllThreeByteOrders() {
        val z = z64("SUPER MARIO 64", 'J')
        for (rom in listOf(z, v64(z), n64(z))) {
            val h = Systems.n64Header(rom, "")
            assertEquals("J", h.region)
            assertEquals("SUPER MARIO 64", h.title)
        }
        assertEquals(0x3F, 0x3E xor 1)
        assertEquals(0x3D, (0x3E and 3.inv()) + 3 - (0x3E and 3))
    }

    @Test fun countryMapping() {
        for (c in "EN") assertEquals("U", Systems.n64Header(z64("X", c), "").region)
        for (c in "PDFISUWXYH") assertEquals("E", Systems.n64Header(z64("X", c), "").region)
        for (c in "J") assertEquals("J", Systems.n64Header(z64("X", c), "").region)
        for (c in "A7B?") assertEquals("", Systems.n64Header(z64("X", c), "").region)
    }

    @Test fun nameTagWinsAndBadHeadersAreEmpty() {
        assertEquals("U", Systems.n64Header(z64("X", 'J'), "U").region)
        assertEquals("", Systems.n64Header(ByteArray(0x40), "").region)
        assertEquals("E", Systems.n64Header(ByteArray(8), "E").region)
        assertNull(Systems.n64Normalized(ByteArray(0x20)))
    }

    @Test fun homeHeaderRoutesN64() {
        assertEquals("J", Systems.homeHeader("z64", z64("X", 'J'), "Game.z64").region)
        assertEquals("U", Systems.homeHeader("v64", v64(z64("X", 'J')), "Game (USA).v64").region)
        assertTrue(Systems.headerBytes("n64") >= 0x40)
    }
}
