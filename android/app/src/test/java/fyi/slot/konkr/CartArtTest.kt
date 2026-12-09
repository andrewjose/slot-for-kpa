package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

class CartArtTest {
    /** A w x h picture: opaque inside `box`, transparent elsewhere. */
    private fun render(w: Int, h: Int, box: CartArt.Rect): (Int, Int) -> Int = { x, y ->
        if (x >= box.left && x < box.right && y >= box.top && y < box.bottom) 255 else 0
    }

    @Test fun cartShelvesAreNeoGeoOnlyAndBoxArtSystemsAskForNoMedia() {
        assertEquals(setOf("NEOGEO"), CartArt.CART_SHELVES)
        assertTrue(CartArt.wantsMedia("NEOGEO"))
        assertEquals("cart", CartArt.kindOf("NEOGEO"))
        // 3.0.13: N64, Disk System and PS2 are box art only; PlayStation joined in 3.0.14.
        assertEquals(setOf("N64", "FDS", "PS2", "PSX"), CartArt.BOX_ART_SYSTEMS)
        for (system in CartArt.BOX_ART_SYSTEMS) assertFalse(system, CartArt.wantsMedia(system))
    }

    @Test fun aStaleScanIsOneOfTheBoxArtSystemsWithACartOrDiscSidecar() {
        val dir = java.io.File.createTempFile("stale", "").apply { delete(); mkdirs() }
        try {
            val label = java.io.File(dir, "a.png").apply { writeBytes(byteArrayOf(1)) }
            assertFalse(CartArt.isStaleScan("N64", label))
            CartArt.markKind(label, CartArt.KIND_CART)
            assertTrue(CartArt.isStaleScan("N64", label))
            assertTrue(CartArt.isStaleScan("FDS", label))
            assertFalse(CartArt.isStaleScan("NEOGEO", label))
            CartArt.markKind(label, CartArt.KIND_DISC)
            assertTrue(CartArt.isStaleScan("PS2", label))
            // PlayStation shows box art only since 3.0.14: a disc scan of it is stale.
            assertTrue(CartArt.isStaleScan("PSX", label))
            assertFalse(CartArt.isStaleScan("SATURN", label))
        } finally { dir.deleteRecursively() }
    }

    @Test fun discArtIsLookedUpForTheTwoSystemsThatHaveADiscItemOnTheShelf() {
        // The shelf draws a round disc (slot-ui HomeMould::Disc) for these.
        assertTrue(CartArt.DISC_ON_SHELF)
        assertEquals(setOf("SATURN", "DREAMCAST"), CartArt.DISC_SYSTEMS)
        for (system in listOf("SATURN", "DREAMCAST")) {
            assertTrue(system, CartArt.wantsMedia(system))
            assertEquals(system, "disc", CartArt.kindOf(system))
        }
        // PlayStation (3.0.14), PSP and TurboGrafx-CD keep their cases and box art.
        for (system in listOf("PSX", "PSP", "TGCD")) assertFalse(system, CartArt.wantsMedia(system))
    }

    @Test fun aCartRenderIsCutDownToItsLabelWindow() {
        // A 400x360 picture with the cart in x 20..380, y 10..350 (360x340).
        val box = CartArt.Rect(20, 10, 380, 350)
        val keep = CartArt.keep("NEOGEO", 400, 360, render(400, 360, box))!!
        val w = CartArt.WINDOWS.getValue("NEOGEO")
        assertEquals(20 + (w[0] * 360).toInt(), keep.left)
        assertEquals(10 + (w[1] * 340).toInt(), keep.top)
        assertEquals((w[2] * 360).toInt(), keep.width)
        assertEquals((w[3] * 340).toInt(), keep.height)
        // The window stays inside the cart.
        assertTrue(keep.left >= box.left && keep.right <= box.right)
        assertTrue(keep.top >= box.top && keep.bottom <= box.bottom)
    }

    @Test fun everyWindowFitsInsideTheOutline() {
        for ((system, w) in CartArt.WINDOWS) {
            assertTrue(system, w[0] >= 0f && w[1] >= 0f && w[0] + w[2] <= 1f && w[1] + w[3] <= 1f)
        }
        assertEquals(CartArt.CART_SHELVES, CartArt.WINDOWS.keys)
    }

    @Test fun aFlatScanIsKeptWhole() {
        // Opaque corners: a label scan already, nothing to cut.
        val keep = CartArt.keep("NEOGEO", 300, 200) { _, _ -> 255 }!!
        assertEquals(CartArt.Rect(0, 0, 300, 200), keep)
    }

    @Test fun aDiscIsTrimmedToItsOutlineNotWindowed() {
        val disc = CartArt.Rect(30, 30, 270, 270)
        val keep = CartArt.keep("PS2", 300, 300, render(300, 300, disc))!!
        assertEquals(disc, keep)
    }

    @Test fun emptyOrTinyPicturesAreRefused() {
        assertNull(CartArt.keep("NEOGEO", 300, 300) { _, _ -> 0 })
        assertNull(CartArt.keep("NEOGEO", 8, 8) { _, _ -> 255 })
        // A speck of a cart: the window would be under the minimum side.
        assertNull(CartArt.keep("NEOGEO", 300, 300, render(300, 300, CartArt.Rect(100, 100, 110, 110))))
    }

    @Test fun theNeoGeoCartWindowIsSlotsAesLabelWell() {
        // 3.0.13: slot.'s own AES cart (312 x 226): the label well is 145 x 97 at
        // (84, 1), 47% of the width and 43% of the height, at the top.
        val w = CartArt.WINDOWS.getValue("NEOGEO")
        assertEquals(84f / 312, w[0], 1e-6f)
        assertEquals(1f / 226, w[1], 1e-6f)
        assertEquals(145f / 312, w[2], 1e-6f)
        assertEquals(97f / 226, w[3], 1e-6f)
        // A 624 x 452 render (2x) keeps a landscape label, ~1.5:1 like the well.
        val box = CartArt.Rect(2, 2, 626, 454)
        val keep = CartArt.keep("NEOGEO", 628, 456, render(628, 456, box))!!
        val ratio = keep.width.toFloat() / keep.height
        assertTrue("$ratio", ratio in 1.4f..1.6f)
        // At the top of the cart: well above its middle.
        assertTrue(keep.bottom < (box.top + box.bottom) / 2)
    }

    @Test fun theKindSidecarRoundTripsBesideTheLabel() {
        val dir = java.nio.file.Files.createTempDirectory("kind").toFile()
        try {
            val label = java.io.File(dir, "abc123.png")
            label.writeBytes(ByteArray(1))
            assertNull(CartArt.kindOf(label))
            CartArt.markKind(label, CartArt.KIND_DISC)
            // slot-ui reads `<label>.kind` (label_is_disc), so the name must match.
            assertEquals("disc", java.io.File(dir, "abc123.kind").readText())
            assertEquals("disc", CartArt.kindOf(label))
            CartArt.markKind(label, CartArt.KIND_CART)
            assertEquals("cart", CartArt.kindOf(label))
            // A label from the box (no kind) removes the marker: a case again.
            CartArt.markKind(label, null)
            assertNull(CartArt.kindOf(label))
            assertFalse(java.io.File(dir, "abc123.kind").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
