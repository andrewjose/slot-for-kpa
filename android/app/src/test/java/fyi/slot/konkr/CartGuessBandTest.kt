package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

/** Which carts get their file name across the label (Andrew, 2026-11-29). */
class CartGuessBandTest {
    @Test fun aHackTagMarksAHack() {
        assertTrue(CartGuess.hackTagged("Ghosts'n Goblins (GBC) [Fair Knight v0.11].gbc"))
        assertTrue(CartGuess.hackTagged("Super Mario Land (World) (QoL v1.2).gb"))
        assertFalse(CartGuess.hackTagged("Ghosts'n Goblins (USA, Europe).gbc"))
        assertFalse(CartGuess.hackTagged("Pokemon - Emerald Version (USA, Europe) (Rev 1) [!].gba"))
    }

    @Test fun plainJapaneseReleasesGetTheBandButMultiRegionOnesDont() {
        assertTrue(CartGuess.japaneseCart(Systems.GBA,
            "Korokoro Puzzle - Happy Panecchu! (Japan).gba", null))
        assertFalse(CartGuess.japaneseCart(Systems.SNES, "Mario Paint (Japan, USA) (En).sfc", null))
        assertFalse(CartGuess.japaneseCart(Systems.GBA, "Metroid Fusion (USA).gba", null))
        assertFalse(CartGuess.japaneseCart(Systems.GBA, "Homebrew.gba", null))
    }
}
