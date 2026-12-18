package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Test

class RomNamesTest {
    @Test fun articleMove() {
        assertEquals("The Legend of Zelda - A Link (USA)", RomNames.moveArticle("Legend of Zelda, The - A Link (USA)"))
        assertEquals("The Legend of Zelda", RomNames.moveArticle("Legend of Zelda, The"))
        assertEquals("A Hero", RomNames.moveArticle("Hero, A"))
        assertEquals("The Name (USA) [!]", RomNames.moveArticle("Name, The (USA) [!]"))
        assertEquals("the Dig Dug: Rev", RomNames.moveArticle("Dig Dug, the: Rev"))
        // the article must end the title part
        assertEquals("Zelda, Theme Park", RomNames.moveArticle("Zelda, Theme Park"))
        assertEquals("Man, An Ordinary Day", RomNames.moveArticle("Man, An Ordinary Day"))
        // a following letter (even a non-ASCII one) is not a word boundary
        assertEquals("Bard, Theo\u0301", RomNames.moveArticle("Bard, Theo\u0301"))
        assertEquals("Bard, Th\u00e9o", RomNames.moveArticle("Bard, Th\u00e9o"))
    }

    @Test fun stemOf() {
        assertEquals("Game (USA)", RomNames.stemOf("psx/Game (USA).chd"))
        assertEquals(".hidden", RomNames.stemOf("dir/.hidden"))
        assertEquals("a.b", RomNames.stemOf("a.b.c"))
        assertEquals("noext", RomNames.stemOf("x.y/noext"))
    }

    @Test fun foldEdgeCases() {
        // accents, composed and decomposed, fold alike
        assertEquals("pokemon emerald", RomNames.fold("Pok\u00e9mon - Emerald"))
        assertEquals("pokemon emerald", RomNames.fold("Poke\u0301mon - Emerald"))
        assertEquals("nandus x", RomNames.fold("\u00d1and\u00fa\u2019s `X`"))
        // & becomes 'and'; apostrophes vanish without leaving a space
        assertEquals("tom and jerrys cafe", RomNames.fold("Tom & Jerry's Caf\u00e9"))
        assertEquals("rock and roll", RomNames.fold("Rock&Roll"))
        assertEquals("dont stop", RomNames.fold("Don't Stop"))
        // NFKD compatibility forms: full-width letters, ideographic space, ligatures
        assertEquals("full width", RomNames.fold("\uff26\uff55\uff4c\uff4c\u3000\uff37\uff49\uff44\uff54\uff48"))
        assertEquals("office", RomNames.fold("o\ufb03ce"))
        // punctuation runs collapse; edges trimmed; nothing left is empty
        assertEquals("a b c", RomNames.fold("  a -- b...c  "))
        assertEquals("", RomNames.fold("!!!"))
        assertEquals("", RomNames.fold(""))
    }

    @Test fun keys() {
        val n = "Legend of Zelda, The - A Link to the Past (USA) [!].sfc"
        assertEquals("the legend of zelda a link to the past usa", RomNames.fullKey(n))
        assertEquals("the legend of zelda a link to the past", RomNames.titleKey(n))
        assertEquals("tom and jerrys cafe usa", RomNames.fullKey("Tom & Jerry's Caf\u00e9 (USA).gba"))
        assertEquals("tom and jerrys cafe", RomNames.titleKey("Tom & Jerry's Caf\u00e9 (USA).gba"))
        assertEquals("game", RomNames.titleKey("Game (Disc 1) [b].chd"))
    }

    @Test fun editDistanceIsOptimalStringAlignment() {
        assertEquals(1, RomNames.editDistance("zero", "zreo", 2))   // a transposition costs 1
        assertEquals(3, RomNames.editDistance("ca", "abc", 5))      // OSA (full Damerau would say 2)
        assertEquals(3, RomNames.editDistance("abcdef", "a", 2))    // length gap beyond limit: limit+1
        assertEquals(0, RomNames.editDistance("same", "same", 1))
    }

    @Test fun matchVectors() {
        val v = RomVectors.load("match.json")
        val systems = RomVectors.strings(v.getJSONArray("systems"))
        val lib = v.getJSONArray("library")
        val units = (0 until lib.length()).map {
            val u = lib.getJSONObject(it)
            RomNames.Candidate(u.getString("id"), u.getString("system"), u.getString("title"),
                RomVectors.strings(u.getJSONArray("files")))
        }
        val cases = v.getJSONArray("cases")
        assertEquals(20, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = RomNames.match(units, c.getString("query"), systems)
            assertEquals("tier of '${c.getString("query")}'", c.getInt("tier"), got.tier)
            assertEquals("ids of '${c.getString("query")}'", RomVectors.strings(c.getJSONArray("ids")), got.ids)
        }
    }
}
