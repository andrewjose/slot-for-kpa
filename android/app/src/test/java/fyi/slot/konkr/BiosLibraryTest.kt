package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Test

class BiosLibraryTest {
    @Test fun aBiosStillListedButUnreadableIsKept() {
        val known = setOf("gba_bios.bin", "gb_bios.bin", "scph5501.bin")
        // gb_bios.bin is listed (its read failed): only the one gone goes.
        assertEquals(setOf("scph5501.bin"),
            BiosLibrary.removable(known, setOf("gba_bios.bin", "gb_bios.bin")))
        assertEquals(emptySet<String>(), BiosLibrary.removable(known, known))
    }
}
