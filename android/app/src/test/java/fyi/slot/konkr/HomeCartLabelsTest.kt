package fyi.slot.konkr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.CRC32

class HomeCartLabelsTest {
    private fun rom(platform: String, name: String, region: String = "", maker: String = "") =
        HomeCartLabels.Rom("content://x", platform, name, "$name.rom", 1, 1, region, maker)

    @Test
    fun shellsFollowTheRegionAndPublisher() {
        assertEquals("fc", HomeCartLabels.shell(rom(Systems.NES, "Super Mario Bros. 3 (Japan)")))
        assertEquals("nes", HomeCartLabels.shell(rom(Systems.NES, "Super Mario Bros. (Japan, USA)")))
        assertEquals("snes_us", HomeCartLabels.shell(rom(Systems.SNES, "Super Mario World (USA)")))
        assertEquals("snes", HomeCartLabels.shell(rom(Systems.SNES, "Super Mario World (Japan)")))
        assertEquals("snes_us", HomeCartLabels.shell(rom(Systems.SNES, "smw", region = "U")))
        assertEquals("md_jp", HomeCartLabels.shell(rom(Systems.MD, "Sonic (Japan)")))
        assertEquals("md_ea", HomeCartLabels.shell(rom(Systems.MD, "Road Rash (USA, Europe)", maker = "(C)T-50 1991.SEP")))
        assertEquals("md", HomeCartLabels.shell(rom(Systems.MD, "Road Rash (Europe)", maker = "(C)T-50 1991.SEP")))
    }

    @Test
    fun translationsCountAsJapanAfterNameTagsAndBeforeHeaders() {
        val adventure = rom(Systems.NES, "Adventure Island 4 (English v1.0)")
        assertEquals("J", HomeCartLabels.preferredRegion(adventure))
        assertEquals("fc", HomeCartLabels.shell(adventure))
        assertEquals(listOf("jp"), HomeCartLabels.labelRegions(adventure))
        // A translation patch normally leaves the header alone; it must not turn this US.
        assertEquals("fc", HomeCartLabels.shell(rom(Systems.NES, "Adventure Island 4 (English v1.0)", region = "U")))
        // An explicit filename region always wins.
        val usa = rom(Systems.NES, "Adventure Island 4 (USA) (English v1.0)", region = "J")
        assertEquals("U", HomeCartLabels.preferredRegion(usa))
        assertEquals("nes", HomeCartLabels.shell(usa))
        assertEquals("us", HomeCartLabels.labelRegions(usa).first())
        // Untagged, non-translated names still use the header and otherwise keep the NES shape.
        assertEquals("U", HomeCartLabels.preferredRegion(rom(Systems.NES, "Untagged Ordinary Game", region = "U")))
        assertEquals("nes", HomeCartLabels.shell(rom(Systems.NES, "Untagged Ordinary Game")))
        // The same fixtures as Rust home_pick: SNES/MD and the new N64/Saturn rule's inputs.
        assertEquals("snes", HomeCartLabels.shell(rom(Systems.SNES, "Tales of Phantasia [T-En]", region = "U")))
        assertEquals("jp", HomeCartLabels.labelRegions(rom(Systems.SNES, "Tales of Phantasia [T-En]", region = "U")).first())
        assertEquals("snes_us", HomeCartLabels.shell(rom(Systems.SNES, "Tales of Phantasia (USA) [T-En]", region = "J")))
        assertEquals("md_jp", HomeCartLabels.shell(rom(Systems.MD, "Bare Knuckle III (English v1.0)", region = "U")))
        assertEquals("md", HomeCartLabels.shell(rom(Systems.MD, "Bare Knuckle III (USA) (English v1.0)", region = "J")))
        assertEquals("jp", HomeCartLabels.labelRegions(rom(Systems.NGP, "Metal Slug [T-En]")).first())
        assertEquals("jp", HomeCartLabels.labelRegions(rom(Systems.WS, "Gunpey (English v1.0)")).first())
        // Explicit regions outside J/U/E are not overwritten by translation detection.
        val korea = rom(Systems.NES, "Game (Korea) [T-En]", region = "J")
        assertEquals("OTHER", HomeCartLabels.preferredRegion(korea))
        assertEquals("nes", HomeCartLabels.shell(korea))
        assertEquals("eu", HomeCartLabels.labelRegions(korea).first())
        assertEquals("U", HomeCartLabels.preferredRegion(rom(Systems.SNES, "Game (UE) [T-En]", region = "J")))
        assertEquals("U", HomeCartLabels.preferredRegion(rom(Systems.SNES, "Game (ue) [T-En]", region = "J")))
        assertEquals("OTHER", HomeCartLabels.preferredRegion(rom(Systems.NES, "Game (Taiwan) [T-En]", region = "J")))
    }

    /** The same table as Rust home_art's REGION_PARITY: name, explicit tag,
     *  and whether the region rule makes it Japan (the N64/Saturn Japan case). */
    private val regionParity = listOf(
        Triple("Game (Japan)", "J", true),
        Triple("Game (J)", "J", true),
        Triple("Game (j) [T-En]", "J", true),
        Triple("Game (Asia)", "J", true),
        Triple("Game (Japan) [T-En by X]", "J", true),
        Triple("Game (USA)", "U", false),
        Triple("Game (U) [!]", "U", false),
        Triple("Game (World)", "U", false),
        Triple("Game (UE)", "U", false),
        Triple("Game (JU)", "U", false),
        Triple("Game (JUE)", "U", false),
        Triple("Game (ue) [T-En]", "U", false),
        Triple("Game (Japan, USA)", "U", false),
        Triple("Game (USA Beta) [T-En]", "U", false),
        Triple("Game (usa beta) [T-En]", "U", false),
        Triple("Game (Europe)", "E", false),
        Triple("Game (Japan, Europe)", "E", false),
        Triple("Game (Europe, Japan)", "E", false),
        Triple("Game (Korea) [T-En]", "OTHER", false),
        Triple("Game (Taiwan) [T-En]", "OTHER", false),
        Triple("Game (Korea, Taiwan) [T-En]", "OTHER", false),
        Triple("Game (Hong Kong, Korea) [T-En]", "OTHER", false),
        Triple("Game (Brazil Beta) [T-En]", "OTHER", false),
        Triple("Game [T-En]", null, true),
        Triple("Game (T-En by X)", null, true),
        Triple("Game Translation", null, true),
        Triple("Game", null, false),
    )

    @Test
    fun explicitRegionMatchesTheRustParityTable() {
        for ((name, explicit, japan) in regionParity) {
            assertEquals(name, explicit, HomeCartLabels.explicitRegion(name))
            assertEquals(name, japan, HomeCartLabels.preferredRegion(rom(Systems.NES, name)) == "J")
        }
    }

    @Test
    fun artRegionFollowsTheExplicitTagTheCaseShapeUses() {
        assertEquals("USA", HomeCartLabels.artRegion("Game (Japan, USA).z64"))
        assertEquals("EUROPE", HomeCartLabels.artRegion("Game (Japan, Europe).z64"))
        assertEquals("JAPAN", HomeCartLabels.artRegion("Game (Asia).z64"))
        assertEquals("OTHER", HomeCartLabels.artRegion("Game (Taiwan) [T-En].z64"))
        assertEquals("USA", HomeCartLabels.artRegion("Game (ue) [T-En].sfc"))
        assertEquals("JAPAN", HomeCartLabels.artRegion("Game (j) [T-En].sfc"))
        // A finer ArtGuess name in the same group is kept.
        assertEquals("WORLD", HomeCartLabels.artRegion("Game (World).z64"))
        assertEquals("FRANCE", HomeCartLabels.artRegion("Game (France).sfc"))
        assertEquals("KOREA", HomeCartLabels.artRegion("Game (Korea) [T-En].sfc"))
        assertEquals("OTHER", HomeCartLabels.artRegion("Game (Hong Kong, Korea) [T-En].sfc"))
        assertEquals("OTHER", HomeCartLabels.artRegion("Game (Brazil Beta) [T-En].sfc"))
        // The prefix rule ignores case, as Rust region_prefix does.
        assertEquals("USA", HomeCartLabels.artRegion("Game (usa beta) [T-En].sfc"))
        // No explicit tag: null, so callers keep translation -> Japan and the header.
        assertNull(HomeCartLabels.artRegion("Game [T-En].z64"))
        assertNull(HomeCartLabels.artRegion("Game.z64"))
    }

    @Test
    fun neoGeoPocketAndWonderSwanCartsHaveTheirOwnShellAndLabelRegions() {
        assertEquals(25, HomeCartLabels.systemId(Systems.NGP))
        assertEquals(45, HomeCartLabels.systemId(Systems.WS))
        // Color carts are separate ScreenScraper systems (82, 46); the extension picks, the sibling backs up.
        fun named(platform: String, file: String) = HomeCartLabels.Rom("content://x", platform, file, file, 1, 1, "", "")
        assertEquals(listOf(82, 25), HomeCartLabels.systemIds(named(Systems.NGP, "Dive Alert.ngc")))
        assertEquals(listOf(25, 82), HomeCartLabels.systemIds(named(Systems.NGP, "Dive Alert.ngp")))
        assertEquals(listOf(46, 45), HomeCartLabels.systemIds(named(Systems.WS, "Gunpey.wsc")))
        assertEquals(listOf(45, 46), HomeCartLabels.systemIds(named(Systems.WS, "Gunpey.ws")))
        assertEquals("ngp", HomeCartLabels.shell(rom(Systems.NGP, "Metal Slug 1st Mission (World)")))
        assertEquals("ws", HomeCartLabels.shell(rom(Systems.WS, "Gunpey (Japan)")))
        // One shape across regions: the cart's own region first.
        assertEquals("jp", HomeCartLabels.labelRegions(rom(Systems.WS, "Gunpey (Japan)")).first())
        assertEquals("us", HomeCartLabels.labelRegions(rom(Systems.NGP, "Sonic Pocket Adventure (USA)")).first())
        assertEquals("eu", HomeCartLabels.labelRegions(rom(Systems.NGP, "Dive Alert (Europe)")).first())
    }

    @Test
    fun labelsComeFromTheShellsRegion() {
        assertEquals(listOf("jp"), HomeCartLabels.labelRegions(rom(Systems.NES, "Dig Dug (Japan)")))
        assertEquals("us", HomeCartLabels.labelRegions(rom(Systems.NES, "Metroid (USA)")).first())
        assertEquals("eu", HomeCartLabels.labelRegions(rom(Systems.NES, "Metroid (Europe)")).first())
        assertEquals(listOf("us"), HomeCartLabels.labelRegions(rom(Systems.SNES, "Super Metroid (USA)")))
        assertEquals("jp", HomeCartLabels.labelRegions(rom(Systems.SNES, "Super Metroid (Japan)")).first())
    }

    @Test
    fun theScanWinsThenTheRenderOfTheRightRegion() {
        val json = JSONObject("""{"response":{"jeu":{"medias":[
            {"type":"support-2D","region":"us","url":"https://a/2d-us"},
            {"type":"support-texture","region":"jp","url":"https://a/tex-jp"},
            {"type":"support-texture","region":"us","url":"https://a/tex-us"},
            {"type":"wheel","region":"us","url":"https://a/wheel"}]}}}""")
        val medias = HomeCartLabels.medias(json)
        assertEquals("https://a/tex-us", HomeCartLabels.pick(medias, rom(Systems.SNES, "Game (USA)"))?.url)
        val noScan = medias.filter { it.type != "support-texture" }
        assertEquals("https://a/2d-us", HomeCartLabels.pick(noScan, rom(Systems.SNES, "Game (USA)"))?.url)
        assertNull(HomeCartLabels.pick(noScan, rom(Systems.SNES, "Game (Europe)")))
    }

    @Test
    fun checksumsSkipDumpHeaders() {
        val body = ByteArray(40000) { (it * 7).toByte() }
        val ines = byteArrayOf(0x4e, 0x45, 0x53, 0x1a) + ByteArray(12) + body
        val (whole, bare) = HomeCartLabels.checksums(ByteArrayInputStream(ines))
        fun crc(b: ByteArray) = CRC32().apply { update(b) }.value.toString(16).uppercase().padStart(8, '0')
        assertEquals(crc(ines), whole)
        assertEquals(crc(body), bare)
        val plain = ByteArray(0x8000) { it.toByte() }
        assertNull(HomeCartLabels.checksums(ByteArrayInputStream(plain)).second)
        val copier = ByteArray(512) + plain
        assertEquals(crc(plain), HomeCartLabels.checksums(ByteArrayInputStream(copier)).second)
    }

    @Test fun aCartIsHashedOncePerRunUntilItsFileChanges() {
        val rom = HomeCartLabels.Rom("content://hash-memo", "NES", "t", "f.nes", 100L, 5L, "", "")
        var reads = 0
        val read = { reads++; "AAAAAAAA" to (null as String?) }
        repeat(3) { assertEquals("AAAAAAAA", HomeCartLabels.checksumsOf(rom, read).first) }
        assertEquals(1, reads)
        HomeCartLabels.checksumsOf(rom.copy(size = 101L), read)
        assertEquals(2, reads)
        HomeCartLabels.checksumsOf(rom.copy(size = 101L, modified = 6L), read)
        assertEquals(3, reads)
    }
}
