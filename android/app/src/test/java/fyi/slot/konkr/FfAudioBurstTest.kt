package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FfAudioBurstTest {
    @Test fun sumsOneBurstAndReportsItOnce() {
        val burst = FfAudioBurst()
        assertNull(burst.finish())
        burst.read(2000, 0x101, shortArrayOf(5, -300, 7, 9), 4)
        burst.wrote(4, 2L)
        burst.read(2000, 0x101, shortArrayOf(), 0)
        assertEquals("FF audio summary: speed=2.0x switch=on mode=android-stretch chunks=1 empty=1 read=4 " +
            "written=4 peak=300 played_frames=2", burst.finish())
        assertNull(burst.finish())
    }

    @Test fun aSwitchedOffBurstShowsNothingRead() {
        val burst = FfAudioBurst()
        burst.read(3000, 0x001, ShortArray(8), 0)
        assertEquals("FF audio summary: speed=3.0x switch=off mode=android-stretch chunks=0 empty=1 read=0 " +
            "written=0 peak=0 played_frames=0", burst.finish())
    }
}
