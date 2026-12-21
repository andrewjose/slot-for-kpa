package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderRegionScanTest {
    @Test fun readsOnlyDiscsAndN64WithNoRegionYet() {
        assertTrue(Systems.needsHeaderRegion(Systems.SATURN, "chd", "", false))
        assertTrue(Systems.needsHeaderRegion(Systems.PSX, "cue", "", false))
        assertTrue(Systems.needsHeaderRegion(Systems.PS2, "iso", "", false))
        assertTrue(Systems.needsHeaderRegion(Systems.PSP, "pbp", "", false))
        assertTrue(Systems.needsHeaderRegion(Systems.N64, "z64", "", false))
    }

    @Test fun nameRegionMarkerAndOtherSystemsSkipTheRead() {
        assertFalse(Systems.needsHeaderRegion(Systems.SATURN, "chd", "J", false))
        assertFalse(Systems.needsHeaderRegion(Systems.SATURN, "chd", "", true))
        assertFalse(Systems.needsHeaderRegion(Systems.N64, "z64", "", true))
        assertFalse(Systems.needsHeaderRegion(Systems.N64, "z64", "", false, zipped = true))
        assertFalse(Systems.needsHeaderRegion(Systems.SNES, "sfc", "", false))
        assertFalse(Systems.needsHeaderRegion(Systems.DREAMCAST, "chd", "", false))
        assertFalse(Systems.needsHeaderRegion(Systems.TGCD, "chd", "", false))
    }

    @Test fun onlyTheExtensionsRustReadsAreRead() {
        assertFalse(Systems.needsHeaderRegion(Systems.PSX, "img", "", false))
        assertFalse(Systems.needsHeaderRegion(Systems.PS2, "cso", "", false))
        assertFalse(Systems.needsHeaderRegion(Systems.SATURN, "mdf", "", false))
        assertTrue(Systems.needsHeaderRegion(Systems.PSX, "bin", "", false))
    }

    @Test fun firstMarkedScanCountsAsAChange() {
        fun index(v: Int, region: String) = """[{"uri":"u1","title":"T","platform":"SATURN",""" +
            """"home_region":"$region","home_region_v":$v}]"""
        // Same entry, empty region, but now marked: must be saved.
        assertFalse(RomLibrary.sameIndex(index(0, ""), index(2, "")))
        assertFalse(RomLibrary.sameIndex(index(0, ""), index(2, "J")))
        assertTrue(RomLibrary.sameIndex(index(2, ""), index(2, "")))
    }

    @Test fun markerIsVersionThree() = assertEquals(3, Systems.HOME_REGION_VERSION)

    // A Saturn or PS1 CHD scanned by the reader before 3.1 was stamped version 2
    // with an empty region; it must be read again, not trusted for good.
    @Test fun anEmptyRegionFromAnOlderReaderIsReadAgain() {
        assertFalse(Systems.regionMarkCurrent(0))
        assertFalse(Systems.regionMarkCurrent(2))
        assertTrue(Systems.regionMarkCurrent(Systems.HOME_REGION_VERSION))
        assertTrue(Systems.regionMarkCurrent(Systems.HOME_REGION_VERSION + 1))
        assertTrue(Systems.needsHeaderRegion(Systems.SATURN, "chd", "", Systems.regionMarkCurrent(2)))
        assertFalse(Systems.needsHeaderRegion(Systems.SATURN, "chd", "", Systems.regionMarkCurrent(3)))
    }
}
