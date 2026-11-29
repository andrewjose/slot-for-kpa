package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomWarmCacheTest {
    @Test fun aCopyIsReusedOnlyWhileTheRomIsUnchanged() {
        val copied = RomWarmCache.stamp(4_194_304, 1_700_000_000_000)
        assertEquals("4194304:1700000000000", copied)
        assertTrue(RomWarmCache.canReuse(copied, RomWarmCache.stamp(4_194_304, 1_700_000_000_000)))
        assertFalse(RomWarmCache.canReuse(copied, RomWarmCache.stamp(4_194_304, 1_700_000_999_000)))
        assertFalse(RomWarmCache.canReuse(copied, RomWarmCache.stamp(8_388_608, 1_700_000_000_000)))
    }

    @Test fun withoutASizeOrDateTheRomIsCopiedAgain() {
        assertNull(RomWarmCache.stamp(-1, 1_700_000_000_000))
        assertNull(RomWarmCache.stamp(4_194_304, 0))
        assertFalse(RomWarmCache.canReuse(null, null))
        assertFalse(RomWarmCache.canReuse("1:2", null))
        assertFalse(RomWarmCache.canReuse(null, "1:2"))
    }
}
