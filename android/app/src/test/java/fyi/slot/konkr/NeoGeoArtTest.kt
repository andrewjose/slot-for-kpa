package fyi.slot.konkr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NeoGeoArtTest {
    private val sets = NeoGeoSets.parse(sequenceOf(
        "mslug\t\tMetal Slug - Super Vehicle-001",
        "mslugh\tmslug\tMetal Slug (hack)",
        "kof98\t\tThe King of Fighters '98",
        "kof98a\tkof98\tThe King of Fighters '98 (alternate)",
        "savagere\t\tSavage Reign / Fu'un Mokushiroku",
        "savagereb\tsavagere\tSavage Reign / Fu'un Mokushiroku (Boss Hack)",
    ))
    private fun key(file: String, title: String = "", known: Set<String>) = NeoGeoArt.keyIn(
        sets, file, title, has = { it in known },
        resolve = { name -> if (name in known) name else NeoGeoArt.parentSet(name) { it in known } })

    @Test fun aFilesOwnSetIsTheKey() {
        assertEquals("mslug", key("mslug.neo", known = setOf("mslug")))
        assertEquals("mslug", key("MSLUG.zip", known = setOf("mslug")))
    }

    @Test fun aCloneWearsItsParentsArtWhenItHasNone() {
        assertEquals("kof98", key("kof98a.neo", known = setOf("kof98")))
    }

    @Test fun anOriginalTheSetOnlyHasAsACloneUsesTheClone() {
        assertEquals("savagereb", key("savagere.neo", known = setOf("savagereb")))
    }

    @Test fun aRenamedNeoIsFoundByItsHeaderTitle() {
        assertEquals("kof98", key("game001.neo", "The King of Fighters '98", known = setOf("kof98")))
        // No title, no set: the file's stem comes back.
        assertEquals("game001", key("game001.neo", known = setOf("kof98")))
    }

    @Test fun scansArePickedByRegionThenAnyRegionAndFrontRendersAreIgnored() {
        data class E(val type: String, val region: String)
        val list = listOf(E("support-2D", "wor"), E("support-texture", "jp"), E("support-texture", "us"))
        assertEquals(E("support-texture", "us"), NeoGeoArt.pick(list, "mslug.neo", { it.type }, { it.region }))
        assertEquals(E("support-texture", "jp"), NeoGeoArt.pick(list, "Metal Slug (Japan).neo", { it.type }, { it.region }))
        // Only another region's scan: still used rather than no label.
        val jp = listOf(E("support-texture", "jp"))
        assertEquals(jp[0], NeoGeoArt.pick(jp, "mslug (USA).neo", { it.type }, { it.region }))
        // Only a front render: nothing.
        assertNull(NeoGeoArt.pick(listOf(E("support-2D", "us")), "mslug.neo", { it.type }, { it.region }))
    }

    @Test fun regionsFollowTheFilename() {
        assertEquals("jp", NeoGeoArt.regionsFor("Foo (Japan).neo").first())
        assertEquals("us", NeoGeoArt.regionsFor("Foo (USA).neo").first())
        assertEquals("eu", NeoGeoArt.regionsFor("foo.neo").first())
        assertEquals("jp", NeoGeoArt.regionsFor("Foo (English v1.0).neo").first())
        assertEquals("us", NeoGeoArt.regionsFor("Foo (USA) (English v1.0).neo").first())
        assertEquals("us", NeoGeoArt.regionsFor("Foo (Japan, USA).neo").first())
        assertEquals("jp", NeoGeoArt.regionsFor("Foo (J).neo").first())
        assertEquals("eu", NeoGeoArt.regionsFor("Foo (Korea) [T-En].neo").first())
        assertEquals("us", NeoGeoArt.regionsFor("Foo (UE) [T-En].neo").first())
        assertEquals("us", NeoGeoArt.regionsFor("Foo (ue) [T-En].neo").first())
        assertEquals("eu", NeoGeoArt.regionsFor("Foo (Taiwan) [T-En].neo").first())
    }

    @Test fun neoGeoLabelsOf3012AreDroppedOnceAndCartStudiosStay() {
        val dir = java.nio.file.Files.createTempDirectory("neo").toFile()
        try {
            val covers = java.io.File(dir, "disc-covers").apply { mkdirs() }
            fun label(uri: String) = CartLabelPaths.file(dir, uri).also { it.parentFile?.mkdirs(); it.writeBytes(ByteArray(9)) }
            fun cover(uri: String) = java.io.File(covers, CartLabelPaths.file(dir, uri).name).also { it.writeBytes(ByteArray(9)) }
            val a = label("content://auto"); CartArt.markKind(a, CartArt.KIND_CART); cover("content://auto")
            val b = label("content://box"); val bc = cover("content://box")
            val s = label("content://studio")
            val state = JSONObject().put("content://auto", JSONObject()).put("content://studio", JSONObject()).put("content://other", JSONObject())
            assertTrue(NeoGeoArt.dropOldLabels(dir, covers, state, listOf("content://auto", "content://box", "content://studio")))
            assertFalse(a.exists()); assertNull(CartArt.kindOf(a))
            assertFalse(b.exists()); assertFalse(bc.exists())
            assertTrue(s.exists())
            assertFalse(state.has("content://auto")); assertFalse(state.has("content://studio"))
            assertTrue(state.has("content://other"))
            assertTrue(state.optBoolean("_neogeo_art_v1"))
            // Once: the second call does nothing.
            val again = label("content://auto")
            assertFalse(NeoGeoArt.dropOldLabels(dir, covers, state, listOf("content://auto")))
            assertTrue(again.exists())
        } finally { dir.deleteRecursively() }
    }
}
