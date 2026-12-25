package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemsTest {
    @Test fun extensionsFileCartsOnTheirShelf() {
        assertEquals("NES", Systems.platformFor("FC"))
        assertEquals("SNES", Systems.platformFor("smc"))
        assertEquals("MD", Systems.platformFor("gen"))
        assertEquals("GB", Systems.platformFor("gb"))
        assertEquals("PSP", Systems.platformFor("cso"))
        assertEquals(null, Systems.platformFor("zso"))
    }

    @Test fun coreFoldersFollowTheNativePickOnlyWhenItRunsTheSystem() {
        assertEquals("bsnes", Systems.coreFolder("bsnes", "sfc"))
        assertEquals("Snes9x", Systems.coreFolder("mgba", "sfc"))
        assertEquals("Genesis Plus GX", Systems.coreFolder("", "md"))
        assertEquals("PicoDrive", Systems.coreFolder("picodrive", "bin"))
        assertEquals("Nestopia", Systems.coreFolder("nestopia", "nes"))
        assertEquals("mGBA", Systems.coreFolder("gambatte", "gba"))
        assertEquals("Gambatte", Systems.coreFolder("gambatte", "gbc"))
        // Private files use the same key as the native side.
        assertEquals("genesis_plus_gx", Systems.keyForFolder("Genesis Plus GX"))
        assertEquals("mgba", Systems.keyForFolder("mGBA"))
        assertEquals("FCEUmm", Systems.folderForKey("fceumm"))
    }

    @Test fun playStationDiscsArePlayedInPlace() {
        assertEquals("PSX", Systems.platformFor("chd"))
        assertEquals("PSX", Systems.platformFor("PBP"))
        // A cue sheet and an ISO too (the cue's tracks are found at launch).
        assertEquals("PSX", Systems.platformFor("cue"))
        assertEquals("PSX", Systems.platformFor("ISO"))
        assertTrue(Systems.isDisc("CHD") && Systems.isHome("chd"))
        assertFalse(Systems.isDisc("bin"))
        assertFalse("PSX" in Systems.HOME_PLATFORMS)
        assertEquals("PCSX-ReARMed", Systems.coreFolder("", "chd"))
        assertEquals("PCSX-ReARMed", Systems.coreFolder("snes9x", "pbp"))
        assertEquals("pcsx_rearmed", Systems.keyForFolder("PCSX-ReARMed"))
        assertTrue("chd" in Systems.ROM_EXTENSIONS)
        assertEquals("ab12.chd", DiscSource.linkName("ab12", "CHD"))
        assertEquals("/proc/self/fd/57", DiscSource.fdPath(57))
        // ES-DE's psx folder is searched now that slot. plays it.
        assertFalse("psx" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        // So is the psp folder: its games go to the PPSSPP app.
        assertFalse("psp" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertTrue("psvita" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
    }

    @Test fun anIsoInAPspFolderIsAPspGame() {
        assertEquals("PSP", Systems.platformFor("iso", tgcdFolder = false, pspFolder = true))
        assertEquals("PSP", Systems.platformFor("chd", tgcdFolder = false, pspFolder = true))
        assertEquals("PSX", Systems.platformFor("iso", tgcdFolder = false))
        assertEquals("a CSO is always the PSP's", "PSP", Systems.platformFor("cso"))
        assertTrue(Systems.isDisc("CSO") && "cso" in Systems.ROM_EXTENSIONS)
        assertTrue(Systems.isPspFolder("PSP") && !Systems.isPspFolder("psx"))
        assertEquals("org.ppsspp.ppsspp", PspHandoff.PACKAGES.last())
    }

    @Test fun n64DumpsInEveryByteOrderGoToTheN64Shelf() {
        for (ext in listOf("z64", "n64", "V64")) assertEquals("N64", Systems.platformFor(ext))
        assertTrue("z64" in Systems.ROM_EXTENSIONS)
        assertFalse("n64" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertEquals("com.joeysretro.joey64", Joey64Handoff.PACKAGE)
    }

    @Test fun aScannedCartWithoutAHomeHeaderGoesToItsOwnShelf() {
        // 3.0.7/3.0.8 regression: RomLibrary filed .z64 as "GB", so the N64
        // shelf stayed empty and an N64 folder of its own lost every game.
        for (ext in listOf("z64", "N64", "v64")) assertEquals(ext, "N64", Systems.cartShelf(ext))
        assertEquals("NEOGEO", Systems.cartShelf("neo"))
        assertEquals("FDS", Systems.cartShelf("fds"))
        assertEquals("FDS", Systems.cartShelf("qd"))
        assertEquals("GB", Systems.cartShelf("gb"))
        // A saved index keeps a Game Boy cart's own platform (GB or GBC),
        // but not "GB" for an N64 dump.
        assertEquals("N64", Systems.ownShelf("z64"))
        assertEquals(null, Systems.ownShelf("gb"))
        assertEquals(null, Systems.ownShelf("gba"))
        assertEquals(null, Systems.ownShelf("sfc"))
    }

    @Test fun discsInAPs2FolderArePs2Games() {
        for (ext in listOf("iso", "chd", "cso", "zso", "gz"))
            assertEquals(ext, "PS2", Systems.platformFor(ext, tgcdFolder = false, ps2Folder = true))
        assertEquals("PSX", Systems.platformFor("iso", tgcdFolder = false))
        assertEquals("PSP", Systems.platformFor("cso", tgcdFolder = false))
        assertTrue(Systems.isPs2Folder("PS2") && Systems.isPs2Folder("PlayStation 2"))
        assertFalse(Systems.isPs2Folder("psx"))
        assertTrue(Systems.isDisc("zso") && "gz" in Systems.ROM_EXTENSIONS)
        assertFalse("ps2" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertEquals("com.armsx2", Armsx2Handoff.PACKAGES.first())
    }

    @Test fun discsInASaturnFolderAreSaturnGamesAndNothingElseIs() {
        // Equal to slot_store::Platform::Saturn.dir_name().
        assertEquals("SATURN", Systems.SATURN)
        for (ext in listOf("chd", "cue", "iso", "bin", "mds", "ccd", "CUE"))
            assertEquals(ext, "SATURN", Systems.platformFor(ext, tgcdFolder = false, saturnFolder = true))
        // Outside a Saturn folder the same files keep their old shelf.
        assertEquals("PSX", Systems.platformFor("chd", tgcdFolder = false))
        assertEquals("PSX", Systems.platformFor("cue", tgcdFolder = false))
        assertEquals("MD", Systems.platformFor("bin", tgcdFolder = false))
        // MDS/CCD are folder-only: no shelf without the folder, and the scan skips them.
        assertEquals(null, Systems.platformFor("mds"))
        assertEquals(null, Systems.platformFor("ccd"))
        assertTrue("mds" in Systems.ROM_EXTENSIONS && "ccd" in Systems.ROM_EXTENSIONS)
        assertTrue(Systems.isDisc("mds") && Systems.isHome("ccd"))
        // The folder names: ES-DE's saturn and saturnjp, and the others.
        for (name in listOf("saturn", "saturnjp", "SegaSaturn", "Sega Saturn", "sega_saturn"))
            assertTrue(name, Systems.isSaturnFolder(name))
        assertFalse(Systems.isSaturnFolder("psx") || Systems.isSaturnFolder("dreamcast"))
        // The All Systems scan no longer skips them.
        assertFalse("saturn" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertFalse("saturnjp" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        // A .bin beside a cue sheet is its track, never a game; so is any .m3u.
        assertTrue(Systems.isNotAGameInDiscFolder("bin", folderHasSheet = true))
        assertFalse("a lone .bin is a game here", Systems.isNotAGameInDiscFolder("bin", folderHasSheet = false))
        assertFalse(Systems.isNotAGameInDiscFolder("cue", folderHasSheet = true))
        assertTrue(Systems.isNotAGameInDiscFolder("m3u", folderHasSheet = false))
        assertEquals(setOf("cue", "gdi"), Systems.TRACK_SHEET_EXT)
    }

    @Test fun discsInADreamcastFolderAreDreamcastGames() {
        assertEquals("DREAMCAST", Systems.DREAMCAST)
        for (ext in listOf("chd", "gdi", "cdi", "cue", "iso", "bin", "GDI"))
            assertEquals(ext, "DREAMCAST", Systems.platformFor(ext, tgcdFolder = false, dreamcastFolder = true))
        assertEquals(null, Systems.platformFor("gdi"))
        assertEquals(null, Systems.platformFor("cdi"))
        assertTrue("gdi" in Systems.ROM_EXTENSIONS && "cdi" in Systems.ROM_EXTENSIONS)
        assertTrue(Systems.isDisc("gdi") && Systems.isHome("cdi"))
        for (name in listOf("dreamcast", "segadreamcast", "dc", "DC", "Sega Dreamcast"))
            assertTrue(name, Systems.isDreamcastFolder(name))
        assertFalse(Systems.isDreamcastFolder("saturn") || Systems.isDreamcastFolder("ps2"))
        assertFalse("dreamcast" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        // MDS/CCD are not Dreamcast's, GDI/CDI are not Saturn's.
        assertEquals("PSX", Systems.platformFor("iso", tgcdFolder = false, saturnFolder = false,
            dreamcastFolder = false))
        assertFalse("mds" in Systems.DREAMCAST_EXT || "gdi" in Systems.SATURN_EXT)
        // A .gdi beside .bin/.raw tracks: only the sheet is a game.
        assertTrue(Systems.isNotAGameInDiscFolder("bin", folderHasSheet = true))
    }

    @Test fun launcherShelvesNeverShareAFolderRuleWithAnother() {
        // Each launcher folder family is disjoint from the others and from the libretro ones.
        val ps2 = listOf("ps2", "playstation 2")
        val saturn = listOf("saturn", "saturnjp", "segasaturn")
        val dreamcast = listOf("dreamcast", "segadreamcast", "dc")
        for (n in saturn) assertFalse(n, Systems.isPs2Folder(n) || Systems.isDreamcastFolder(n) ||
            Systems.isTgcdFolder(n) || Systems.isPspFolder(n))
        for (n in dreamcast) assertFalse(n, Systems.isPs2Folder(n) || Systems.isSaturnFolder(n) ||
            Systems.isTgcdFolder(n) || Systems.isPspFolder(n))
        for (n in ps2) assertFalse(n, Systems.isSaturnFolder(n) || Systems.isDreamcastFolder(n))
        // And a PS2 folder's CHD stays the PS2's, a Saturn folder's the Saturn's.
        assertEquals("PS2", Systems.platformFor("chd", tgcdFolder = false, ps2Folder = true))
        assertEquals("SATURN", Systems.platformFor("chd", tgcdFolder = false, saturnFolder = true))
        assertEquals("DREAMCAST", Systems.platformFor("chd", tgcdFolder = false, dreamcastFolder = true))
        assertEquals("N64 dumps ignore every folder", "N64",
            Systems.platformFor("z64", tgcdFolder = false, saturnFolder = true, dreamcastFolder = true))
    }

    @Test fun theSaturnAndDreamcastHandoffsNameTheirApps() {
        assertEquals(listOf("org.devmiyax.yabasanshioro2.pro", "org.devmiyax.yabasanshioro2"),
            YabaSanshiroHandoff.PACKAGES)
        assertEquals("org.uoyabause.android.Yabause", YabaSanshiroHandoff.ACTIVITY)
        assertEquals("org.uoyabause.android.FileNameEx", YabaSanshiroHandoff.EXTRA_PATH)
        assertEquals("org.uoyabause.android.FileNameUri", YabaSanshiroHandoff.EXTRA_URI)
        assertEquals("com.flycast.emulator", FlycastHandoff.PACKAGES.first())
        assertEquals("com.flycast.emulator.MainActivity", FlycastHandoff.ACTIVITY)
        // Document ids resolve to storage paths; anything odd to null.
        assertEquals("/storage/emulated/0/ROMs/saturn/NiGHTS.cue",
            YabaSanshiroHandoff.pathOfDocumentId("primary:ROMs/saturn/NiGHTS.cue"))
        assertEquals("/storage/1A2B-3C4D/Games/x.chd",
            YabaSanshiroHandoff.pathOfDocumentId("1A2B-3C4D:Games/x.chd"))
        assertEquals(null, YabaSanshiroHandoff.pathOfDocumentId("primary:"))
        assertEquals(null, YabaSanshiroHandoff.pathOfDocumentId("no-volume"))
        assertEquals(null, YabaSanshiroHandoff.pathOfDocumentId("primary:a/../b"))
        // A path up to Android 11 when there is one; the URI from Android 12 on.
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AROMs/document/primary%3AROMs%2Fx.cue"
        assertEquals("org.uoyabause.android.FileNameEx" to "/p",
            YabaSanshiroHandoff.gameExtra(30, uri, "/p"))
        assertEquals("org.uoyabause.android.FileNameUri" to uri, YabaSanshiroHandoff.gameExtra(31, uri, "/p"))
        assertEquals("org.uoyabause.android.FileNameUri" to uri, YabaSanshiroHandoff.gameExtra(29, uri, null))
    }

    @Test fun aChdInATurboGrafxCdFolderIsATurboGrafxCdGame() {
        assertEquals("TGCD", Systems.platformFor("chd", tgcdFolder = true))
        assertEquals("PSX", Systems.platformFor("chd", tgcdFolder = false))
        assertEquals("a PBP is the PlayStation's", "PSX", Systems.platformFor("pbp", tgcdFolder = true))
        assertEquals("TGCD", Systems.platformFor("cue", tgcdFolder = true))
        assertEquals("Beetle PCE Fast can't read an ISO", "PSX", Systems.platformFor("iso", tgcdFolder = true))
        assertTrue(Systems.isTgcdFolder("tg-cd") && Systems.isTgcdFolder("PCEngineCD"))
        assertFalse(Systems.isTgcdFolder("psx"))
        assertFalse("tg-cd" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertFalse("pcenginecd" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        // The native side's pick names the core of a CHD.
        assertEquals("Beetle PCE Fast", Systems.coreFolder("mednafen_pce_fast", "chd"))
        assertEquals("PCSX-ReARMed", Systems.coreFolder("", "chd"))
        assertEquals(setOf("Beetle PCE Fast"), Systems.coreFoldersFor("TGCD"))
        assertEquals("mednafen_pce_fast", Systems.keyForFolder("Beetle PCE Fast"))
    }

    @Test fun anFdsFileIsADiskPlayedByTheNesCores() {
        // Equal to slot_store::Platform::Fds.dir_name().
        assertEquals("FDS", Systems.FDS)
        assertEquals("FDS", Systems.platformFor("fds"))
        assertEquals("FDS", Systems.platformFor("QD"))
        assertEquals("NES", Systems.platformFor("nes"))
        assertTrue("fds" in Systems.ROM_EXTENSIONS && "qd" in Systems.ROM_EXTENSIONS)
        assertTrue(RomLibrary.isSupportedRomExtension("fds"))
        assertFalse(Systems.isDisc("fds") || Systems.isHome("fds"))
        // FCEUmm first (the NES default), Nestopia as the alternate.
        assertEquals("FCEUmm", Systems.coreFolder("", "fds"))
        assertEquals("Nestopia", Systems.coreFolder("nestopia", "fds"))
        assertEquals(setOf("FCEUmm", "Nestopia"), Systems.coreFoldersFor("FDS"))
        // ES-DE's fds folder is searched now that slot. plays it.
        assertFalse("fds" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
    }

    @Test fun aNeoFileHeaderNamesItsGame() {
        fun neo(name: String): ByteArray {
            val header = ByteArray(0x150)
            "NEO".forEachIndexed { i, c -> header[i] = c.code.toByte() }
            header[3] = 1
            name.forEachIndexed { i, c -> header[44 + i] = c.code.toByte() }
            return header
        }
        assertEquals("Garou - Mark of the Wolves", Systems.neoName(neo("Garou - Mark of the Wolves")))
        assertEquals("Padded", Systems.neoName(neo("  Padded  ")))
        assertEquals("", Systems.neoName(neo("")))
        assertEquals("", Systems.neoName(ByteArray(0x150)))
        assertEquals("", Systems.neoName(neo("Bad\u00ffname")))
        assertEquals("", Systems.neoName(ByteArray(8)))
    }

    @Test fun aNeoFileIsANeoGeoCartPlayedByGeolith() {
        // Equal to slot_store::Platform::NeoGeo.dir_name().
        assertEquals("NEOGEO", Systems.NEOGEO)
        assertEquals("NEOGEO", Systems.platformFor("neo"))
        assertEquals("NEOGEO", Systems.platformFor("NEO"))
        // No folder rule: a .neo is a Neo Geo cart wherever it lies.
        assertEquals("NEOGEO", Systems.platformFor("neo", tgcdFolder = true, pspFolder = true, ps2Folder = true))
        assertTrue("neo" in Systems.ROM_EXTENSIONS)
        // .zip is the cartridge container, never a Neo Geo extension (no FinalBurn Neo sets).
        assertFalse("zip" in Systems.ROM_EXTENSIONS)
        assertEquals(null, Systems.platformFor("zip"))
        assertFalse(Systems.isDisc("neo") || Systems.isHome("neo"))
        assertFalse(Systems.NEOGEO in Systems.HOME_PLATFORMS)
        assertEquals("Geolith", Systems.coreFolder("", "neo"))
        assertEquals("Geolith", Systems.coreFolder("geolith", "neo"))
        // Another system's core key never names Neo Geo's folder.
        assertEquals("Geolith", Systems.coreFolder("snes9x", "neo"))
        assertEquals("Geolith", Systems.folderForKey("geolith"))
        assertEquals("geolith", Systems.keyForFolder("Geolith"))
        assertEquals(setOf("Geolith"), Systems.coreFoldersFor("NEOGEO"))
        assertTrue("Geolith" in Systems.CORE_FOLDERS)
        // ES-DE's neogeo folder is searched now that slot. plays it; Neo Geo CD still is not.
        assertFalse("neogeo" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertTrue("neogeocd" in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        assertTrue(RomLibrary.isSupportedRomExtension("neo"))
    }

    @Test fun neoGeoPocketAndWonderSwanFilesAreHomeCartsOnTheirOwnShelves() {
        // Equal to slot_store::Platform::Ngp / Ws .dir_name().
        assertEquals("NGP", Systems.NGP)
        assertEquals("WS", Systems.WS)
        for (ext in listOf("ngp", "NGC", "ngpc")) assertEquals("NGP", Systems.platformFor(ext))
        for (ext in listOf("ws", "WSC")) assertEquals("WS", Systems.platformFor(ext))
        assertTrue(listOf("ngp", "ngc", "ngpc", "ws", "wsc").all { it in Systems.ROM_EXTENSIONS })
        assertTrue(RomLibrary.isSupportedRomExtension("wsc") && RomLibrary.isSupportedRomExtension("ngpc"))
        // Home carts: they get a shell, a label and a header like the NES's.
        assertTrue(Systems.NGP in Systems.HOME_PLATFORMS && Systems.WS in Systems.HOME_PLATFORMS)
        assertTrue(Systems.isHome("ngp") && Systems.isHome("ws") && !Systems.isDisc("ws"))
        assertEquals("U", Systems.homeHeader("ngp", ByteArray(0x200), "Metal Slug (USA)").region)
        // Beetle NeoPop is the default, RACE the alternate; the WonderSwan has one core.
        assertEquals("Beetle NeoPop", Systems.coreFolder("", "ngp"))
        assertEquals("RACE", Systems.coreFolder("race", "ngc"))
        assertEquals("Beetle NeoPop", Systems.coreFolder("mednafen_wswan", "ngp"))
        assertEquals("Beetle WonderSwan", Systems.coreFolder("", "ws"))
        assertEquals("Beetle WonderSwan", Systems.coreFolder("race", "wsc"))
        assertEquals(setOf("Beetle NeoPop", "RACE"), Systems.coreFoldersFor("NGP"))
        assertEquals(setOf("Beetle WonderSwan"), Systems.coreFoldersFor("WS"))
        assertEquals("mednafen_ngp", Systems.keyForFolder("Beetle NeoPop"))
        assertEquals("race", Systems.keyForFolder("RACE"))
        assertEquals("mednafen_wswan", Systems.keyForFolder("Beetle WonderSwan"))
        assertEquals("RACE", Systems.folderForKey("race"))
        assertTrue(Systems.CORE_FOLDERS.containsAll(listOf("Beetle NeoPop", "RACE", "Beetle WonderSwan")))
        // ES-DE's folders are searched now that slot. plays them.
        for (folder in listOf("ngp", "ngpc", "wonderswan", "wonderswancolor")) {
            assertFalse(folder in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
        }
        // Not the NES's, SNES's or Mega Drive's.
        assertEquals("NES", Systems.platformFor("nes"))
        assertEquals("MD", Systems.platformFor("md"))
    }

    @Test fun aWonderSwanCartKeepsItsSaveOnABatteryWhenItsFooterSaysSram() {
        fun rom(type: Int, size: Int = 0x20000) = ByteArray(size).also { it[size - 10 + 5] = type.toByte() }
        assertFalse(Systems.wsBattery(rom(0x00).inputStream()))
        for (type in 0x01..0x05) assertTrue("type $type", Systems.wsBattery(rom(type).inputStream()))
        // EEPROM (0x10 and up) needs no battery.
        assertFalse(Systems.wsBattery(rom(0x10).inputStream()))
        // A cart read in odd pieces still finds its footer.
        val pieces = object : java.io.InputStream() {
            private val data = rom(0x02, 200_001)
            private var at = 0
            override fun read() = if (at < data.size) data[at++].toInt() and 0xff else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at >= data.size) return -1
                val n = minOf(len, 7, data.size - at)
                System.arraycopy(data, at, b, off, n)
                at += n
                return n
            }
        }
        assertTrue(Systems.wsBattery(pieces))
        assertFalse(Systems.wsBattery(ByteArray(4).inputStream()))
    }

    @Test fun binNeedsASegaHeader() {
        val sega = ByteArray(0x200).also { "SEGA GENESIS    ".toByteArray().copyInto(it, 0x100) }
        assertTrue(Systems.acceptsHeader("bin", sega))
        assertFalse(Systems.acceptsHeader("bin", ByteArray(0x200)))
        assertTrue(Systems.acceptsHeader("md", ByteArray(0x200)))
    }

    @Test fun nesBatteryComesFromTheInesHeader() {
        val rom = ByteArray(0x150).also {
            "NES".toByteArray().copyInto(it)
            it[3] = 0x1a
            it[6] = 0x02
        }
        assertTrue(Systems.homeHeader("nes", rom, "Zelda (USA).nes").battery)
        rom[6] = 0
        assertFalse(Systems.homeHeader("nes", rom, "Mario.nes").battery)
        assertEquals("J", Systems.homeHeader("nes", rom, "Mario (Japan).nes").region)
    }

    @Test fun snesHeaderGivesTitleRegionAndBattery() {
        val rom = ByteArray(0x10000)
        val base = 0xffc0
        "ZELDA".padEnd(21).toByteArray().copyInto(rom, base)
        rom[base + 0x15] = 0x21          // HiROM
        rom[base + 0x16] = 0x02          // ROM + RAM + battery
        rom[base + 0x18] = 0x03          // 8 KiB SRAM
        rom[base + 0x19] = 0x00          // Japan
        rom[base + 0x1c] = 0xff.toByte(); rom[base + 0x1d] = 0xff.toByte()
        val header = Systems.homeHeader("sfc", rom, "game.sfc")
        assertEquals("ZELDA", header.title)
        assertEquals("J", header.region)
        assertTrue(header.battery)
        // The file name's No-Intro region wins over the header.
        assertEquals("U", Systems.homeHeader("sfc", rom, "Zelda (USA).sfc").region)
    }

    @Test fun megaDriveHeaderGivesRegionAndBattery() {
        val rom = ByteArray(0x200)
        "SEGA MEGA DRIVE ".toByteArray().copyInto(rom, 0x100)
        "PHANTASY STAR".toByteArray().copyInto(rom, 0x150)
        "RA".toByteArray().copyInto(rom, 0x1b0)
        rom[0x1b2] = 0xf8.toByte()
        "J".toByteArray().copyInto(rom, 0x1f0)
        val header = Systems.homeHeader("md", rom, "ps.md")
        assertEquals("PHANTASY STAR", header.title)
        assertEquals("J", header.region)
        assertTrue(header.battery)
        "JUE".toByteArray().copyInto(rom, 0x1f0)
        assertEquals("U", Systems.homeHeader("md", rom, "ps.md").region)
        "E  ".toByteArray().copyInto(rom, 0x1f0)
        assertEquals("E", Systems.homeHeader("md", rom, "ps.md").region)
        "4  ".toByteArray().copyInto(rom, 0x1f0)
        assertEquals("U", Systems.homeHeader("md", rom, "ps.md").region)
    }

    @Test fun saveMenuShelfNamesMapToShelfCodes() {
        assertEquals(Systems.GBA, Systems.shelfCode("Game Boy Advance"))
        assertEquals(Systems.NEOGEO, Systems.shelfCode("Neo Geo"))
        assertEquals("neo", Systems.zippedExtension(Systems.shelfCode("Neo Geo")!!))
        assertEquals(Systems.NES, Systems.shelfCode("NES"))
        assertEquals(null, Systems.shelfCode("Something Else"))
    }
}
