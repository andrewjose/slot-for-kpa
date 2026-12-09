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
        val all = listOf(disc("n64", "N64"), disc("neo", "NEOGEO"), disc("fds", "FDS"), disc("psp", "PSP"))
        assertTrue(DiscLabels.recheckCartMisses(state, all))
        assertFalse(state.has("n64"))
        assertFalse(state.has("neo"))
        assertFalse(state.has("fds"))
        assertTrue(state.has("psp"))
        // A later miss is kept: the second call does nothing.
        state.put("n64", JSONObject().put("size", 1))
        assertFalse(DiscLabels.recheckCartMisses(state, all))
        assertTrue(state.has("n64"))
    }
}
