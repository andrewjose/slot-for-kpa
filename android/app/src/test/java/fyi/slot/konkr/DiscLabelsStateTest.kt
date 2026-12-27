package fyi.slot.konkr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DiscLabelsStateTest {
    private fun disc(uri: String, platform: String) =
        DiscLabels.Disc(uri, platform, "t", "f", 1L, 2L)

    @Test fun cartShelfMissesAreDroppedOnceForCartArt() {
        val state = JSONObject()
            .put("n64", JSONObject().put("size", 1))
            .put("neo", JSONObject().put("size", 1))
            .put("fds", JSONObject().put("size", 1))
            .put("psp", JSONObject().put("size", 1))
            .put("ps2", JSONObject().put("size", 1))
            .put("saturn", JSONObject().put("size", 1))
            .put("tgcd", JSONObject().put("size", 1))
        val all = listOf(disc("n64", "N64"), disc("neo", "NEOGEO"), disc("fds", "FDS"), disc("psp", "PSP"),
            disc("ps2", "PS2"), disc("saturn", "SATURN"), disc("tgcd", "TGCD"))
        // No list with media art seen yet (old 3-column list, or offline): nothing is used up.
        assertFalse(DiscLabels.recheckCartMisses(state, all, false))
        assertTrue(state.has("n64"))
        assertFalse(state.has(DiscLabels.CART_ART_KEY))
        assertTrue(DiscLabels.recheckCartMisses(state, all, true))
        // 3.0.15: Saturn shows box art too, so its misses are not this recheck's.
        assertTrue(state.has("saturn"))
        assertTrue(state.has("tgcd"))
        assertFalse(state.has("neo"))
        // 3.0.13: N64, Disk System and PS2 are box art only; their misses are
        // forgotten by dropStaleScans, not by this recheck.
        assertTrue(state.has("n64"))
        assertTrue(state.has("fds"))
        assertTrue(state.has("ps2"))
        assertTrue(state.has("psp"))
        // A later miss is kept: the second call does nothing.
        state.put("neo", JSONObject().put("size", 1))
        assertFalse(DiscLabels.recheckCartMisses(state, all, true))
        assertTrue(state.has("neo"))
    }

    @Test fun theBoxArtPassRunsAgainForAStateThatDidV2AndDropsSaturnAndDreamcastDiscScans() {
        val dir = java.nio.file.Files.createTempDirectory("boxart").toFile()
        try {
            val saturn = disc("content://saturn", "SATURN")
            val dreamcast = disc("content://dc", "DREAMCAST")
            val psp = disc("content://psp", "PSP")
            val all = listOf(saturn, dreamcast, psp)
            val saturnLabel = CartLabelPaths.file(dir, saturn.uri).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
            CartArt.markKind(saturnLabel, CartArt.KIND_DISC)
            val dcLabel = CartLabelPaths.file(dir, dreamcast.uri).apply { writeBytes(byteArrayOf(1)) }
            CartArt.markKind(dcLabel, CartArt.KIND_DISC)
            val pspLabel = CartLabelPaths.file(dir, psp.uri).apply { writeBytes(byteArrayOf(1)) }
            CartArt.markKind(pspLabel, CartArt.KIND_DISC)
            // A state that already ran the 3.0.14 pass (v2) runs this one again.
            val state = JSONObject().put("_box_art_v2", true)
                .put(saturn.uri, JSONObject().put("size", 1)).put(psp.uri, JSONObject().put("size", 1))
            assertTrue(DiscLabels.dropStaleScans(dir, state, all))
            assertFalse(saturnLabel.exists()); assertNull(CartArt.kindOf(saturnLabel))
            assertFalse(dcLabel.exists()); assertNull(CartArt.kindOf(dcLabel))
            assertFalse(state.has(saturn.uri))
            // PSP is not a box-art system: its label, sidecar and miss stay.
            assertTrue(pspLabel.exists()); assertEquals("disc", CartArt.kindOf(pspLabel))
            assertTrue(state.has(psp.uri))
            // Once only.
            assertFalse(DiscLabels.dropStaleScans(dir, state, all))
        } finally { dir.deleteRecursively() }
    }

    @Test fun aDiscIsIdentifiedOncePerRunUntilItsFileChanges() {
        val first = DiscLabels.Disc("content://memo", "PSX", "t", "f", 10L, 20L)
        var reads = 0
        val read = { reads++; "SLUS-00001" }
        var picks = 0
        val pick = { picks++; "Game (USA)" to true }
        for (i in 1..3) {
            assertEquals("SLUS-00001", DiscLabels.serialOf(first, read))
            assertEquals("Game (USA)", DiscLabels.chosen(first, pick))
        }
        assertEquals(1, reads)
        assertEquals(1, picks)
        DiscLabels.serialOf(first.copy(size = 11L), read)
        DiscLabels.chosen(first.copy(modified = 21L), pick)
        assertEquals(2, reads)
        assertEquals(2, picks)
        DiscLabels.forgetTries()
        DiscLabels.serialOf(first, read)
        assertEquals(3, reads)
    }

    @Test fun aPickMadeWithoutTheListIsAskedAgain() {
        val disc = DiscLabels.Disc("content://unsettled", "PSX", "t", "f", 1L, 1L)
        var picks = 0
        repeat(2) { DiscLabels.chosen(disc) { picks++; "By name" to false } }
        assertEquals(2, picks)
        repeat(2) { assertNull(DiscLabels.chosen(disc) { picks++; null to true }) }
        assertEquals(3, picks)
    }
}
