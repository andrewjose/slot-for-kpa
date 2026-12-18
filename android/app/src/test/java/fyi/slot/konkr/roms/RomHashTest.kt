package fyi.slot.konkr.roms

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RomHashTest {
    @Test fun hashVectors() {
        val cases = RomVectors.load("hash.json").getJSONArray("cases")
        assertEquals(6, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val size = c.getLong("size")
            val src = PatternSource(size)
            assertEquals("size $size", c.getString("hash"), RomHash.contentHash(src))
            if (!c.isNull("offsets")) {
                val want = c.getJSONArray("offsets")
                val expect = LongArray(want.length()) { want.getLong(it) }
                assertArrayEquals("offsets $size", expect, RomHash.samp1Offsets(size))
            }
        }
    }

    @Test fun samp1ReadsOnlySixteenBlocks() {
        val size = 8_547_991_552L
        val src = PatternSource(size)
        val hex = RomHash.samp1Hex(src)
        assertEquals(64, hex.length)
        assertEquals(16, src.reads)
        assertEquals(16L * 65536, src.bytesRead)
        assertEquals(RomHash.samp1Offsets(size).toList(), src.offsets)
        assertEquals(0L, src.offsets.first())
        assertEquals(size, src.offsets.last() + 65536) // the last block ends at the last byte
    }

    @Test fun thresholdIsSixtyFourMiB() {
        assertTrue(RomHash.contentHash(BytesRomSource(ByteArray(0))).startsWith("sha256:"))
        assertTrue(RomHash.contentHash(PatternSource(67_108_864L)).startsWith("sha256:"))
        val big = PatternSource(67_108_865L)
        assertTrue(RomHash.contentHash(big).startsWith("samp1:"))
        assertEquals(16, big.reads)
    }

    @Test fun smallFileReadsInOneMiBSteps() {
        val src = PatternSource(2_500_000L)
        RomHash.contentHash(src)
        assertEquals(3, src.reads)
        assertEquals(2_500_000L, src.bytesRead)
    }
}
