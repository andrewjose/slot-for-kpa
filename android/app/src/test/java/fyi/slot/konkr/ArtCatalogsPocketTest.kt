package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

/** WonderSwan and Neo Geo Pocket labels: their DATs and thumbnail repos. */
class ArtCatalogsPocketTest {
    @Test fun theFourPocketDatsAreListed() {
        assertEquals("no-intro/Bandai - WonderSwan.dat", ArtCatalogs.datPath(Systems.WS))
        assertEquals("no-intro/Bandai - WonderSwan Color.dat", ArtCatalogs.datPath(ArtCatalogs.WSC))
        assertEquals("no-intro/SNK - Neo Geo Pocket.dat", ArtCatalogs.datPath(Systems.NGP))
        assertEquals("no-intro/SNK - Neo Geo Pocket Color.dat", ArtCatalogs.datPath(ArtCatalogs.NGPC))
    }

    @Test fun colorGamesAreTaggedWithTheirShelf() {
        assertEquals(Systems.WS, ArtCatalogs.datTag(ArtCatalogs.WSC))
        assertEquals(Systems.NGP, ArtCatalogs.datTag(ArtCatalogs.NGPC))
        assertEquals(Systems.WS, ArtCatalogs.datTag(Systems.WS))
        // Game Boy keeps its own two tags.
        assertEquals(Systems.GBC, ArtCatalogs.datTag(Systems.GBC))
    }

    @Test fun aShelfWithNoDatHasNoCatalogAndThatIsNotAnOutage() {
        assertTrue(ArtCatalogs.hasCartCatalog(Systems.WS))
        assertTrue(ArtCatalogs.hasCartCatalog(Systems.NGP))
        assertFalse(ArtCatalogs.hasCartCatalog(Systems.N64))
        assertFalse(ArtCatalogs.hasCartCatalog("NOPE"))
    }

    @Test fun colorCartsLookInTheColorRepoFirst() {
        assertEquals(listOf("Bandai_-_WonderSwan", "Bandai_-_WonderSwan_Color"),
            ArtCatalogs.cartThumbRepoOrder(Systems.WS, "Game (Japan).ws"))
        assertEquals(listOf("Bandai_-_WonderSwan_Color", "Bandai_-_WonderSwan"),
            ArtCatalogs.cartThumbRepoOrder(Systems.WS, "Game (Japan).WSC"))
        assertEquals(listOf("SNK_-_Neo_Geo_Pocket_Color", "SNK_-_Neo_Geo_Pocket"),
            ArtCatalogs.cartThumbRepoOrder(Systems.NGP, "Game.ngc"))
        assertEquals(listOf("SNK_-_Neo_Geo_Pocket_Color", "SNK_-_Neo_Geo_Pocket"),
            ArtCatalogs.cartThumbRepoOrder(Systems.NGP, "Game.ngpc"))
        assertTrue(ArtCatalogs.cartThumbRepoOrder(Systems.NES, "Game.nes").isEmpty())
    }

    @Test fun thumbnailUrlsEscapeLikeLibretro() {
        assertEquals(
            "https://raw.githubusercontent.com/libretro-thumbnails/Bandai_-_WonderSwan_Color/master/" +
                "Named_Boxarts/Mr.%20Driller%20%28Japan%29.png",
            ArtCatalogs.cartThumbUrl("Bandai_-_WonderSwan_Color", "Named_Boxarts", "Mr. Driller (Japan)"))
        assertTrue(ArtCatalogs.cartThumbUrl("r", "Named_Titles", "A: B").endsWith("/A_%20B.png"))
    }
}
