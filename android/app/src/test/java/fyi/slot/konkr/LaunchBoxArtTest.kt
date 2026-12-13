package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

class LaunchBoxArtTest {
    private val list = """
        Gundam Battle Universe	Gundam Battle Universe (Japan)	Japan=gbu-jp.jpg
        Tales of Phantasia: Narikiri Dungeon X		Japan=ndx.jpg
        Crisis Core: Final Fantasy VII		Europe=cc-eu.jpg;Japan=cc-jp.jpg;North America=cc-na.jpg
        No Boxes Here
    """.trimIndent()

    @Test fun readsNamesAlternatesAndOneBoxPerRegion() {
        val entries = LaunchBoxArt.parse(list)
        assertEquals(3, entries.size)
        assertEquals(listOf("Gundam Battle Universe (Japan)"), entries[0].alternates)
        assertEquals("cc-na.jpg", entries[2].boxes["North America"])
    }

    @Test fun translationsAndJapaneseDiscsWearTheJapaneseBox() {
        val crisis = LaunchBoxArt.parse(list)[2].boxes
        assertEquals("Japan", LaunchBoxArt.pickRegion(crisis, "Crisis Core (English v1.0).iso"))
        assertEquals("Japan", LaunchBoxArt.pickRegion(crisis, "Crisis Core (Japan).iso"))
        assertEquals("Europe", LaunchBoxArt.pickRegion(crisis, "Crisis Core (Europe).iso"))
        assertEquals("North America", LaunchBoxArt.pickRegion(crisis, "Crisis Core.iso"))
        assertEquals("North America", LaunchBoxArt.pickRegion(crisis, "Crisis Core (USA) (English v1.0).iso"))
        // Only a Japanese box: that one.
        assertEquals("Japan", LaunchBoxArt.pickRegion(mapOf("Japan" to "x.jpg"), "Anything (USA).iso"))
    }

    @Test fun theBoxRegionIsTheCaseShapesExplicitTag() {
        val crisis = LaunchBoxArt.parse(list)[2].boxes
        assertEquals("North America", LaunchBoxArt.pickRegion(crisis, "Crisis Core (Japan, USA).iso"))
        assertEquals("Europe", LaunchBoxArt.pickRegion(crisis, "Crisis Core (Japan, Europe).iso"))
        assertEquals("Japan", LaunchBoxArt.pickRegion(crisis, "Crisis Core (Asia).iso"))
        assertEquals("North America", LaunchBoxArt.pickRegion(crisis, "Crisis Core (Taiwan) [T-En].iso"))
        assertEquals("North America", LaunchBoxArt.pickRegion(crisis, "Crisis Core (ue) [T-En].iso"))
        assertEquals("Japan", LaunchBoxArt.pickRegion(crisis, "Crisis Core (j) [T-En].iso"))
        assertEquals("Japan", LaunchBoxArt.pickRegion(crisis, "Crisis Core (j).iso"))
    }

    private val withMedia = """
        Super Mario 64		North America=sm64-box.jpg	Japan=sm64-cart-jp.png;North America=sm64-cart-na.png
        Metal Slug 3			World=ms3-cart.png
        Banjo-Kazooie	Banjo to Kazooie no Daibouken	Europe=bk-box.jpg
        Old Three Column Game	Alt	North America=old.jpg
    """.trimIndent()

    @Test fun theOptionalFourthColumnCarriesCartAndDiscArt() {
        val entries = LaunchBoxArt.parse(withMedia)
        assertEquals(4, entries.size)
        assertEquals("sm64-cart-jp.png", entries[0].media["Japan"])
        assertEquals("sm64-box.jpg", entries[0].boxes["North America"])
        // Media art alone keeps the game (empty box column).
        assertTrue(entries[1].boxes.isEmpty())
        assertEquals("ms3-cart.png", entries[1].media["World"])
        // A list without the column still reads, with no media.
        assertTrue(entries[2].media.isEmpty())
        assertTrue(entries[3].media.isEmpty())
    }

    @Test fun aLineWithNeitherBoxNorMediaIsDropped() {
        assertEquals(0, LaunchBoxArt.parse("Nothing\t\t\t\nAlso Nothing\t\t").size)
    }

    @Test fun mediaLookupsOnlyConsiderGamesWithMedia() {
        val entries = LaunchBoxArt.parse(withMedia)
        val cart = LaunchBoxArt.pick(entries, "Super Mario 64 (USA).z64", LaunchBoxArt.Kind.MEDIA)!!
        assertEquals("Super Mario 64", cart.first.name)
        assertEquals("North America", cart.second)
        // Banjo has a box but no cart art: no media pick, the box lookup finds it.
        assertNull(LaunchBoxArt.pick(entries, "Banjo-Kazooie (Europe).z64", LaunchBoxArt.Kind.MEDIA))
        assertEquals("Banjo-Kazooie",
            LaunchBoxArt.pick(entries, "Banjo-Kazooie (Europe).z64", LaunchBoxArt.Kind.BOX)!!.first.name)
        // A media-only game is never a box answer.
        assertNull(LaunchBoxArt.pick(entries, "Metal Slug 3.neo", LaunchBoxArt.Kind.BOX))
        assertEquals("World", LaunchBoxArt.pick(entries, "Metal Slug 3.neo", LaunchBoxArt.Kind.MEDIA)!!.second)
    }

    @Test fun aJapaneseCartIsPreferredForTranslatedGames() {
        val sm64 = LaunchBoxArt.parse(withMedia)[0].media
        assertEquals("Japan", LaunchBoxArt.pickRegion(sm64, "Super Mario 64 (English v1.0).z64"))
    }

    @Test fun aThreeColumnListHasNoMediaSoItIsStaleOnce() {
        assertTrue(LaunchBoxArt.hasMedia(LaunchBoxArt.parse(withMedia)))
        assertFalse(LaunchBoxArt.hasMedia(LaunchBoxArt.parse(
            "Banjo-Kazooie\tBanjo\tEurope=bk-box.jpg\nOld\tAlt\tNorth America=old.jpg")))
        assertFalse(LaunchBoxArt.hasMedia(emptyList()))
    }
}
