package fyi.slot.konkr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LabelAdoptTest {
    private val root: File = Files.createTempDirectory("slot-adopt").toFile()

    @After fun cleanUp() { root.deleteRecursively() }

    private fun uri(folder: String, name: String = "Game.sfc") =
        "content://docs/tree/primary%3A$folder/document/primary%3A$folder%2F$name"

    private fun cart(folder: String, name: String = "Game.sfc", size: Long = 1024) =
        LabelAdopt.Cart(uri(folder, name), Systems.SNES, name, size, 5)

    private fun label(uri: String) = CartLabelPaths.file(root, uri)

    private fun side(uri: String, ext: String) =
        File(root, "Labels/${CartLabelPaths.key(uri)}.$ext")

    private fun save(uri: String, text: String = "art", picked: Boolean = false, mtime: Long = 1_000_000) {
        label(uri).parentFile!!.mkdirs()
        label(uri).writeText(text)
        label(uri).setLastModified(mtime)
        if (picked) side(uri, "picked").writeText("")
    }

    private val carried = ArrayList<LabelAdopt.Move>()

    private fun run(vararg carts: LabelAdopt.Cart, orphans: List<LabelAdopt.Orphan> = emptyList()) =
        LabelAdopt.run(root, carts.toList(), { orphans }) { carried.addAll(it) }

    @Test fun aMovedRomTakesItsLabelSidecarsAndCoverWithIt() {
        val old = uri("A")
        save(old, picked = true)
        side(old, "title").writeText("")
        side(old, "kind").writeText("disc")
        val cover = File(root, "disc-covers/${CartLabelPaths.key(old)}.png")
        cover.parentFile!!.mkdirs()
        cover.writeText("cover")
        assertTrue("the first look only records", run(cart("A")).isEmpty())
        val done = run(cart("B"))
        assertEquals(listOf(false), done.map { it.copy })
        assertEquals(done, carried)
        val new = uri("B")
        assertEquals("art", label(new).readText())
        for (ext in listOf("picked", "title", "kind")) {
            assertTrue(ext, side(new, ext).exists())
            assertFalse(ext, side(old, ext).exists())
        }
        assertFalse(label(old).exists())
        assertEquals("cover", File(root, "disc-covers/${CartLabelPaths.key(new)}.png").readText())
        assertFalse(cover.exists())
        assertTrue("nothing more to do", run(cart("B")).isEmpty())
    }

    @Test fun aSecondCopyOfTheRomGetsACopyAndTheFirstKeepsIts() {
        save(uri("A"), picked = true)
        run(cart("A"))
        assertEquals(listOf(true), run(cart("A"), cart("B")).map { it.copy })
        assertEquals("art", label(uri("A")).readText())
        assertEquals("art", label(uri("B")).readText())
        assertTrue(side(uri("B"), "picked").exists())
    }

    @Test fun aRemovedFolderAddedAgainIsFoundInTheIndex() {
        save(uri("A"))
        run(cart("A"))
        run(cart("Other", "Else.sfc")) // the folder is gone for a while
        run(cart("Other", "Else.sfc"), cart("B"))
        assertEquals("art", label(uri("B")).readText())
    }

    @Test fun aCartWithALabelIsLeftAlone() {
        save(uri("A"), "old", picked = true)
        run(cart("A"))
        save(uri("B"), "new")
        assertTrue(run(cart("B")).isEmpty())
        assertEquals("new", label(uri("B")).readText())
        assertEquals("old", label(uri("A")).readText())
    }

    @Test fun aRemovedLabelIsNotCopiedBackFromItsTwin() {
        save(uri("A"))
        save(uri("B"))
        run(cart("A"), cart("B"))
        label(uri("A")).delete()
        assertTrue(run(cart("A"), cart("B")).isEmpty())
        assertTrue(run(cart("A"), cart("B")).isEmpty())
        assertFalse(label(uri("A")).exists())
    }

    @Test fun aRenamedOrDifferentlySizedFileIsAnotherGame() {
        save(uri("A"))
        run(cart("A"))
        assertTrue(run(cart("B", "Game (v2).sfc"), cart("C", size = 2048)).isEmpty())
        assertTrue(label(uri("A")).exists())
        // Case alone is not a rename.
        assertEquals(1, run(cart("D", "GAME.SFC")).size)
    }

    @Test fun ofTwoCandidatesHisPickThenTheNewestWins() {
        save(uri("A"), "a", mtime = 2_000_000)
        save(uri("B"), "b", mtime = 3_000_000)
        run(cart("A"), cart("B"))
        run(cart("C"))
        assertEquals("b", label(uri("C")).readText())
        side(uri("A"), "picked").writeText("")
        run(cart("D"))
        assertEquals("a", label(uri("D")).readText())
    }

    @Test fun twoNewCartsShareOneOrphanByCopyThenRename() {
        save(uri("A"))
        run(cart("A"))
        assertEquals(listOf(true, false), run(cart("B"), cart("C")).map { it.copy })
        assertEquals("art", label(uri("B")).readText())
        assertEquals("art", label(uri("C")).readText())
        assertFalse(label(uri("A")).exists())
    }

    @Test fun orphansFromBeforeTheIndexAreSalvagedOnAUniqueNameOnly() {
        save(uri("A"), picked = true)
        save(uri("A", "Two.sfc"))
        val orphans = listOf(LabelAdopt.Orphan(uri("A")), LabelAdopt.Orphan(uri("A", "Two.sfc"), 1024))
        run(cart("B"), cart("B", "Two.sfc"), cart("C", "Two.sfc"), orphans = orphans)
        assertEquals("art", label(uri("B")).readText())
        assertTrue(side(uri("B"), "picked").exists())
        assertFalse("two carts of that name", label(uri("B", "Two.sfc")).exists())
        assertFalse(label(uri("C", "Two.sfc")).exists())
        assertTrue(label(uri("A", "Two.sfc")).exists())
    }

    @Test fun salvageChecksTheSizeAndHappensOnce() {
        save(uri("A"))
        val orphan = listOf(LabelAdopt.Orphan(uri("A"), 999))
        assertTrue(run(cart("B"), orphans = orphan).isEmpty())
        assertTrue(run(cart("B"), orphans = listOf(LabelAdopt.Orphan(uri("A")))).isEmpty())
    }

    @Test fun anEmptyLibraryChangesNothing() {
        save(uri("A"))
        assertTrue(run().isEmpty())
        assertFalse(File(root, "Labels/${LabelAdopt.INDEX}").exists())
    }

    @Test fun aTornOrForeignLineIsSkipped() {
        val good = "SNES|game.sfc|1024\t${CartLabelPaths.key(uri("A"))}\t${uri("A")}"
        val torn = "SNES|game.sfc|1024\t${CartLabelPaths.key(uri("B"))}\t${uri("B").dropLast(3)}"
        assertEquals(listOf(uri("A")), LabelAdopt.parse("junk\n$good\n$torn").map { it.uri })
    }

    @Test fun fileNamesComeOutOfSafUris() {
        assertEquals("A + B (USA).sfc",
            LabelAdopt.fileNameOf("content://d/tree/x/document/primary%3ARoms%2FA%20+%20B%20(USA).sfc"))
        assertEquals("Game.sfc", LabelAdopt.fileNameOf("content://d/document/primary%3AGame.sfc"))
    }

    @Test fun redoAllKeepsOnlyTheLinesOfKeptPicks() {
        save(uri("A"), picked = true)
        save(uri("B", "Two.sfc"))
        run(cart("A"), cart("B", "Two.sfc"))
        val text = LabelAdopt.snapshot(root)
        File(root, "Labels/${LabelAdopt.INDEX}").delete()
        LabelAdopt.retain(root, text, setOf(CartLabelPaths.key(uri("A"))))
        assertEquals(listOf(uri("A")), LabelAdopt.parse(LabelAdopt.snapshot(root)!!).map { it.uri })
        LabelAdopt.retain(root, null, emptySet())
    }
}
