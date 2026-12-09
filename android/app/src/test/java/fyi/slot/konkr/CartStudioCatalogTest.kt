package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class CartStudioCatalogTest {
    @Test fun crc32MatchesOriginalSlotStudioReference() {
        val fp = CartStudioCatalog.fingerprintStream(
            ByteArrayInputStream("123456789".toByteArray()))
        assertEquals(0xCBF43926L, fp.crc)
        assertEquals("CBF43926", fp.hex)
    }

    @Test fun headersAreLimitedToTheExactOriginalStudioLength() {
        val bytes = ByteArray(100_000) { (it % 251).toByte() }
        val fp = CartStudioCatalog.fingerprintStream(ByteArrayInputStream(bytes))
        assertArrayEquals(bytes.copyOfRange(0, 0x150), fp.head)
    }

    @Test fun shortRomsAreNeverInventedOrPaddedAsValidHeaders() {
        val bytes = byteArrayOf(1, 2, 3)
        assertArrayEquals(bytes,
            CartStudioCatalog.fingerprintStream(ByteArrayInputStream(bytes)).head)
    }

    @Test fun streamingDoesNotChangeChecksumsAcrossSmallChunks() {
        val bytes = ByteArray(300_000) { (it * 7 % 251).toByte() }
        val small = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 13))
        }
        val a = CartStudioCatalog.fingerprintStream(ByteArrayInputStream(bytes))
        val b = CartStudioCatalog.fingerprintStream(small)
        assertEquals(a.crc, b.crc)
        assertArrayEquals(a.head, b.head)
    }

    @Test fun superNintendoCopierHeadersAreLeftOutAsNoIntroListsThem() {
        val rom = ByteArray(0x8000) { (it * 7 % 251).toByte() }
        val crc = java.util.zip.CRC32().apply { update(rom) }.value
        val headed = ByteArray(512) + rom
        val chunked = object : ByteArrayInputStream(headed) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 300))
        }
        assertEquals(crc, CartStudioCatalog.fingerprintStream(ByteArrayInputStream(rom), copierHeader = true).crc)
        assertEquals(crc, CartStudioCatalog.fingerprintStream(chunked, copierHeader = true).crc)
        // NES and Mega Drive carts are listed whole.
        assertEquals(java.util.zip.CRC32().apply { update(headed) }.value,
            CartStudioCatalog.fingerprintStream(ByteArrayInputStream(headed)).crc)
    }

    @Test fun ownShelfCartsAreAcceptedByTheirOwnExtensionsOnly() {
        assertTrue(CartStudioCatalog.embeddedMatches("N64", "z64"))
        assertTrue(CartStudioCatalog.embeddedMatches("N64", "v64"))
        assertTrue(CartStudioCatalog.embeddedMatches("NEOGEO", "neo"))
        assertTrue(CartStudioCatalog.embeddedMatches("FDS", "fds"))
        // The 3.0.8 mistake: an N64 file on the GB shelf is refused ("Unexpected cartridge platform").
        assertFalse(CartStudioCatalog.embeddedMatches("GB", "z64"))
        assertFalse(CartStudioCatalog.embeddedMatches("GBC", "neo"))
        assertFalse(CartStudioCatalog.embeddedMatches("N64", "neo"))
        assertFalse(CartStudioCatalog.embeddedMatches("NEOGEO", "z64"))
        // Unchanged shelves.
        assertTrue(CartStudioCatalog.embeddedMatches("GBA", "gba"))
        assertTrue(CartStudioCatalog.embeddedMatches("SNES", "sfc"))
        assertFalse(CartStudioCatalog.embeddedMatches("PSX", "chd"))
    }
}
