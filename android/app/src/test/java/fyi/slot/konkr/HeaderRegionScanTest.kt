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

    @Test fun markerIsVersionTwo() = assertEquals(2, Systems.HOME_REGION_VERSION)
}
