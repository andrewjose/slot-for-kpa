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
        // Only a Japanese box: that one.
        assertEquals("Japan", LaunchBoxArt.pickRegion(mapOf("Japan" to "x.jpg"), "Anything (USA).iso"))
    }
}
