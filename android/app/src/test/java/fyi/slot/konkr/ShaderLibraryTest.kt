package fyi.slot.konkr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShaderLibraryTest {
    @Test fun same_sha_needs_no_copy() {
        assertFalse(ShaderLibrary.needsCopy("abc", "abc"))
    }

    @Test fun changed_or_missing_sha_copies() {
        assertTrue(ShaderLibrary.needsCopy("abc", "abd"))
        assertTrue(ShaderLibrary.needsCopy("abc", null))
    }

    @Test fun null_asset_sha_never_copies() {
        assertFalse(ShaderLibrary.needsCopy(null, null))
        assertFalse(ShaderLibrary.needsCopy(null, "abc"))
    }
}
