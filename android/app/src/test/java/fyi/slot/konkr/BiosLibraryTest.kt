package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BiosLibraryTest {
    @Test fun aBiosStillListedButUnreadableIsKept() {
        val known = setOf("gba_bios.bin", "gb_bios.bin", "scph5501.bin")
        // gb_bios.bin is listed (its read failed): only the one gone goes.
        assertEquals(setOf("scph5501.bin"),
            BiosLibrary.removable(known, setOf("gba_bios.bin", "gb_bios.bin")))
        assertEquals(emptySet<String>(), BiosLibrary.removable(known, known))
    }

    /** A blob that starts like a ZIP's first local file header. */
    private fun zipLike(size: Int) = ByteArray(size).also {
        it[0] = 'P'.code.toByte(); it[1] = 'K'.code.toByte(); it[2] = 3; it[3] = 4
    }

    @Test fun aNeoGeoBiosIsAZipOfAnySizeUpTo16MiB() {
        // batocera's neogeo.zip is about 1.7 MB.
        for (name in listOf("neogeo.zip", "aes.zip")) {
            assertTrue(name, BiosLibrary.valid(name, zipLike(1_700_000)))
            assertTrue(name, BiosLibrary.valid(name, zipLike(16 * 1024 * 1024)))
            assertFalse("over 16 MiB: $name", BiosLibrary.valid(name, zipLike(16 * 1024 * 1024 + 1)))
            assertFalse("not a ZIP: $name", BiosLibrary.valid(name, ByteArray(1_700_000)))
            assertFalse("too short: $name", BiosLibrary.valid(name, zipLike(20)))
        }
        assertFalse("another name is no Neo Geo BIOS", BiosLibrary.valid("other.zip", zipLike(1_700_000)))
        assertTrue(BiosLibrary.isZip(zipLike(64)))
    }

    @Test fun theFixedSizeBiosStillNeedTheirExactSize() {
        assertTrue(BiosLibrary.valid("gb_bios.bin", ByteArray(256)))
        assertFalse(BiosLibrary.valid("gb_bios.bin", ByteArray(255)))
        assertTrue(BiosLibrary.valid("scph5501.bin", ByteArray(524_288)))
        assertFalse(BiosLibrary.valid("scph5501.bin", zipLike(1_700_000)))
        assertTrue(BiosLibrary.valid("syscard3.pce", ByteArray(262_144 + 512)))
        // Famicom Disk System: 8 KiB, nothing else.
        assertTrue(BiosLibrary.valid("disksys.rom", ByteArray(8_192)))
        assertFalse(BiosLibrary.valid("disksys.rom", ByteArray(8_193)))
    }
}
