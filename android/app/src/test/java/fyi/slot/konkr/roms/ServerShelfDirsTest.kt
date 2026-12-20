package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerShelfDirsTest {
    private fun f(path: String, ignored: String? = null) = RomServerFile(path, 1L, null, null, 0L, null, ignored)

    @Test fun onlyFoldersWithAListedNonIgnoredFileAreShelves() {
        val files = listOf(
            f("nes/A.nes"), f("NES/B.nes"), f("fds/C.fds"),
            f(".dropin-manifest.json", ignored = ".dropin-manifest.json"),
            f("README.txt"),                                  // a top-level file is never a shelf, ignored or not
            f("_apks/slot.apk", ignored = "_*"),
            f("bios/x.bin", ignored = "bios/"),
            f("psx/notes.txt", ignored = "*.txt"),            // every file of the folder ignored: no shelf
        )
        assertEquals(setOf("nes", "fds"), serverShelfDirs(files))
    }
}
