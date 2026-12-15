package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Test

class PersonalDefaultsTest {
    private val asset = byteArrayOf(1, 2, 3)

    @Test
    fun anUpdatedInstallGetsThePersonalWallpaperOnceUnlessItHasItsOwn() {
        val once = PersonalDefaults.Once.values()
        assertEquals(3, once.size)
        // A built-in choice or none yet: write it and ask Rust to select it.
        for (json in listOf("{}", "{\"wallpaper\":\"black\"}", "{\"wallpaper\":\"default\"}", null, "not json"))
            assertEquals(PersonalDefaults.Once.WRITE_AND_PENDING, PersonalDefaults.onceDecision(json, null, asset))
        // His own picture, already chosen: left alone.
        assertEquals(PersonalDefaults.Once.SKIP,
            PersonalDefaults.onceDecision("{\"wallpaper\":{\"file\":\"mine.png\"}}", null, asset))
        assertEquals(PersonalDefaults.Once.SKIP,
            PersonalDefaults.onceDecision("{\"wallpaper\":{\"file\":\"user.png\"}}", asset, asset))
        // A user.png that is not ours is his: never replaced or selected.
        assertEquals(PersonalDefaults.Once.SKIP,
            PersonalDefaults.onceDecision("{\"wallpaper\":\"black\"}", byteArrayOf(9), asset))
        // Ours is already there (a fresh install seeded it) but not selected.
        assertEquals(PersonalDefaults.Once.PENDING_ONLY,
            PersonalDefaults.onceDecision("{\"wallpaper\":\"black\"}", asset, asset))
    }
}
