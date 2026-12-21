package fyi.slot.konkr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LabelRescrapeTest {
    private val root: File = Files.createTempDirectory("slot-rescrape").toFile()
    private val uri = "content://roms/game.sfc"

    @After fun cleanUp() { root.deleteRecursively(); LabelRescrape.clearForTest() }

    private fun label(text: String = "old"): File {
        val f = CartLabelPaths.file(root, uri)
        f.parentFile!!.mkdirs()
        f.writeText(text)
        return f
    }

    private fun side(label: File, ext: String) =
        File(label.parentFile, label.nameWithoutExtension + ".$ext")

    @Test fun everyShelfMapsToOneLabelPass() {
        assertEquals(LabelRescrape.Pass.HANDHELD, LabelRescrape.passFor(Systems.GBA))
        assertEquals(LabelRescrape.Pass.HANDHELD, LabelRescrape.passFor(Systems.GBC))
        assertEquals(LabelRescrape.Pass.HOME, LabelRescrape.passFor(Systems.SNES))
        assertEquals(LabelRescrape.Pass.HOME, LabelRescrape.passFor(Systems.WS))
        assertEquals(LabelRescrape.Pass.DISC, LabelRescrape.passFor(Systems.PSX))
        assertEquals(LabelRescrape.Pass.DISC, LabelRescrape.passFor(Systems.SATURN))
        assertNull(LabelRescrape.passFor("LAUNCHER"))
        assertNull(LabelRescrape.passFor(""))
    }

    @Test fun aLabelHePickedIsProtectedUnlessForced() {
        val l = label()
        assertNull(LabelRescrape.refusal(root, uri, Systems.SNES, false))
        CartLabelReset.pickedMarker(l).writeText("")
        assertEquals(LabelRescrape.Refusal.USER_PICK, LabelRescrape.refusal(root, uri, Systems.SNES, false))
        assertNull(LabelRescrape.refusal(root, uri, Systems.SNES, true))
        // An unknown shelf or a blank uri is never rescraped.
        assertEquals(LabelRescrape.Refusal.UNSUPPORTED, LabelRescrape.refusal(root, uri, "LAUNCHER", true))
        assertEquals(LabelRescrape.Refusal.UNSUPPORTED, LabelRescrape.refusal(root, "", Systems.SNES, false))
    }

    @Test fun aPickMadeAfterQueueingIsStillProtectedWhenTheRunStarts() {
        val l = label()
        CartLabelReset.pickedMarker(l).writeText("")
        assertFalse(LabelRescrape.stash(root, uri, force = false))
        assertTrue("label untouched", l.exists())
    }

    @Test fun nothingFoundPutsTheOldLabelAndItsSidecarsBack() {
        val l = label()
        CartLabelPaths.markBorrowed(l, true)
        CartArt.markKind(l, "cart")
        assertTrue(LabelRescrape.stash(root, uri))
        assertFalse("seen as unlabelled by the passes", l.exists())
        assertFalse(side(l, "title").exists())
        assertFalse(LabelRescrape.settle(root, uri))
        assertEquals("old", l.readText())
        assertTrue(side(l, "title").exists())
        assertEquals("cart", CartArt.kindOf(l))
        assertFalse(File(root, "label-rescrape/${l.nameWithoutExtension}").exists())
    }

    @Test fun aNewLabelReplacesTheOldOneAndItsSidecars() {
        val l = label()
        CartLabelPaths.markBorrowed(l, true)
        assertTrue(LabelRescrape.stash(root, uri))
        l.writeText("new") // what a pass saves (no borrowed marker this time)
        assertTrue(LabelRescrape.settle(root, uri))
        assertEquals("new", l.readText())
        assertFalse("the old title bar does not leak onto the new label", side(l, "title").exists())
        assertFalse(File(root, "label-rescrape/${l.nameWithoutExtension}").exists())
    }

    @Test fun forceTakesThePickMarkerWithTheLabel() {
        val l = label()
        CartLabelReset.pickedMarker(l).writeText("")
        assertTrue(LabelRescrape.stash(root, uri, force = true))
        l.writeText("auto")
        assertTrue(LabelRescrape.settle(root, uri))
        assertFalse("the new label is an automatic one", CartLabelReset.pickedMarker(l).exists())
        // ... and a failed forced run gives the pick back, marker included.
        val m = label("mine")
        CartLabelReset.pickedMarker(m).writeText("")
        assertTrue(LabelRescrape.stash(root, uri, force = true))
        assertFalse(LabelRescrape.settle(root, uri))
        assertEquals("mine", m.readText())
        assertTrue(CartLabelReset.pickedMarker(m).exists())
    }

    @Test fun anInterruptedRunIsRestoredBeforeTheNextOneStashes() {
        val l = label()
        assertTrue(LabelRescrape.stash(root, uri))
        // The app died here: stash holds the label, nothing on the shelf.
        assertTrue(LabelRescrape.stash(root, uri))
        assertFalse(LabelRescrape.settle(root, uri))
        assertEquals("old", l.readText())
    }

    @Test fun aGameWithNoLabelYetHasNothingToStash() {
        assertTrue(LabelRescrape.stash(root, uri))
        assertFalse(LabelRescrape.settle(root, uri))
    }

    @Test fun droppingTheOldLabelRemovesItWithItsSidecars() {
        val l = label()
        CartLabelPaths.markBorrowed(l, true)
        assertTrue(LabelRescrape.stash(root, uri))
        assertEquals("old", LabelRescrape.stashedLabel(root, uri).readText())
        assertFalse(LabelRescrape.settle(root, uri, dropOld = true))
        assertFalse(l.exists())
        assertFalse(side(l, "title").exists())
        assertFalse(File(root, "label-rescrape/${l.nameWithoutExtension}").exists())
    }

    @Test fun aPickedLabelIsNeverDropped() {
        val l = label("mine")
        CartLabelReset.pickedMarker(l).writeText("")
        assertTrue(LabelRescrape.stash(root, uri, force = true))
        assertFalse(LabelRescrape.settle(root, uri, dropOld = true))
        assertEquals("mine", l.readText())
        assertTrue(CartLabelReset.pickedMarker(l).exists())
    }

    @Test fun aGameIsQueuedOnceAndTakenInOrder() {
        assertTrue(LabelRescrape.enqueue(LabelRescrape.Request("a", Systems.NES)))
        assertFalse(LabelRescrape.enqueue(LabelRescrape.Request("a", Systems.NES, force = true)))
        assertTrue(LabelRescrape.enqueue(LabelRescrape.Request("b", Systems.GB)))
        assertEquals("a", LabelRescrape.poll()?.uri)
        assertEquals("b", LabelRescrape.poll()?.uri)
        assertNull(LabelRescrape.poll())
        assertFalse(LabelRescrape.pending())
    }

    @Test fun aRescrapeCutOffMidwayGetsItsLabelBackOnTheNextStart() {
        val l = label("old")
        side(l, "title").writeText("")
        assertTrue(LabelRescrape.stash(root, uri))
        assertFalse(l.exists()) // set aside, the app is now "killed"
        assertEquals(1, LabelRescrape.recoverAll(root))
        assertEquals("old", l.readText())
        assertTrue(side(l, "title").exists())
        assertFalse(File(File(root, "label-rescrape"), l.nameWithoutExtension).exists())
        assertEquals(0, LabelRescrape.recoverAll(root)) // nothing left to do
    }

    @Test fun recoveryNeverOverwritesALabelSavedSince() {
        val l = label("old")
        assertTrue(LabelRescrape.stash(root, uri))
        l.writeText("new") // a scrape finished before the kill
        assertEquals(0, LabelRescrape.recoverAll(root))
        assertEquals("new", l.readText())
        assertFalse(File(File(root, "label-rescrape"), l.nameWithoutExtension).exists())
    }
}
