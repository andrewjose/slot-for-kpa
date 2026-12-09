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
        // The disc systems with a disc item on the shelf are asked again too.
        assertFalse(state.has("saturn"))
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
}
