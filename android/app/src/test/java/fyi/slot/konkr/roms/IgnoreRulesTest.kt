package fyi.slot.konkr.roms

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** The ignore engine of ROM Sync (docs/rom-sync-spec/20-ignore.md). */
class IgnoreRulesTest {
    private fun specDir(): File {
        var d: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d != null) {
            val f = File(d, "docs/rom-sync-spec")
            if (f.isDirectory) return f
            d = d.parentFile
        }
        throw AssertionError("docs/rom-sync-spec not found above user.dir")
    }

    @Test fun everySharedVectorPasses() {
        val root = JSONObject(File(specDir(), "vectors/ignore.json").readText(Charsets.UTF_8))
        val cases = root.getJSONArray("cases")
        assertEquals(38, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val set = IgnoreRules.layered(c.getString("server"), c.getString("device"), c.optBoolean("builtin", true))
            val r = set.check(c.getString("path"), c.getBoolean("dir"))
            val name = c.getString("name")
            assertEquals(name, c.getBoolean("ignored"), r.ignored)
            val wantRule = if (c.isNull("rule")) null else c.getString("rule")
            assertEquals(name, wantRule, r.rule?.label())
            val wantVia = if (c.isNull("via")) null else c.getString("via")
            assertEquals(name, wantVia, r.via)
        }
    }

    @Test fun builtInRulesStartAtLineTwo() {
        val p = IgnoreRules.parse(IgnoreRules.BUILT_IN, "built-in")
        assertTrue(p.errors.isEmpty())
        assertEquals(23, p.rules.size)
        assertEquals("built-in:2 Thumbs.db", p.rules.first().label())
        assertEquals("built-in:24 _to_delete/", p.rules.last().label())
        assertEquals("built-in:17 \$RECYCLE.BIN/", p.rules.first { it.text.startsWith("\$RECYCLE") }.label())
    }

    @Test fun parseErrorsCarryLineNumbers() {
        val p = IgnoreRules.parse("*.sav\n!\n# c\n/\n[z-a]\nok/", "server")
        assertEquals(listOf(
            "line 2: empty pattern after '!'",
            "line 4: empty pattern",
            "line 5: invalid pattern '[z-a]'",
        ), p.errors)
        assertEquals(listOf(1, 6), p.rules.map { it.line })
    }

    @Test fun crlfInputGivesTheSameRulesAndLineNumbers() {
        val lf = IgnoreRules.parse("# c\n*.sav\n\n!keep.sav\n", "server")
        val crlf = IgnoreRules.parse("# c\r\n*.sav\r\n\r\n!keep.sav\r\n", "server")
        assertEquals(lf.rules.map { it.label() }, crlf.rules.map { it.label() })
        assertEquals(listOf("server:2 *.sav", "server:4 !keep.sav"), crlf.rules.map { it.label() })
        val set = IgnoreRules.layered("*.sav\r\n", "")
        assertTrue(set.check("gb/Tetris.sav", false).ignored)
    }

    @Test fun aBomAtTheStartOfTheServerTextIsSkipped() {
        val set = IgnoreRules.layered("\uFEFF*.sav\n", "")
        val r = set.check("gb/a.sav", false)
        assertTrue(r.ignored)
        assertEquals("server:1 *.sav", r.rule?.label())
    }

    @Test fun trailingSpacesAreDroppedUnlessEscaped() {
        val p = IgnoreRules.parse("a.sav   \nb\\ \n", "server")
        assertEquals("a.sav", p.rules[0].text)
        assertEquals("b\\ ", p.rules[1].text)
        val set = IgnoreSet(p.rules)
        assertTrue(set.check("x/b ", false).ignored)
        assertFalse(set.check("x/b", false).ignored)
    }

    @Test fun deviceRuleCanReIncludeWhatTheServerIgnored() {
        val set = IgnoreRules.layered("/ps2/*", "!/ps2/keep.iso")
        val kept = set.check("ps2/keep.iso", false)
        assertFalse(kept.ignored)
        assertEquals("device:1 !/ps2/keep.iso", kept.rule?.label())
        assertTrue(set.check("ps2/other.iso", false).ignored)
    }

    @Test fun aFileInsideAnIgnoredFolderCannotBeReIncluded() {
        val set = IgnoreRules.layered("/ps2/", "!/ps2/keep.iso")
        val r = set.check("ps2/keep.iso", false)
        assertTrue(r.ignored)
        assertEquals("ps2", r.via)
        assertEquals("server:1 /ps2/", r.rule?.label())
    }

    @Test fun reservedFoldersAreAlwaysSkipped() {
        val set = IgnoreRules.layered("", "!_devices/")
        val r = set.check("_Devices/pocket/roms-status.json", false)
        assertTrue(r.ignored && r.reserved)
        assertTrue(set.check("_requests/x.json", false).reserved)
    }

    @Test fun matchingIsCaseInsensitiveForLiteralsSuffixesAndGlobs() {
        val set = IgnoreRules.layered("Foo/\n*.SAV\n/Snes/Pre*/x?.rom", "")
        assertTrue(set.check("gb/FOO/a.gb", false).ignored)
        assertTrue(set.check("gb/a.sav", false).ignored)
        assertTrue(set.check("snes/PREVIEW/xy.ROM", false).ignored)
        assertFalse(set.check("snes/PREVIEW/xyz.ROM", false).ignored)
        assertFalse(set.check("gb/a.sav.bak", false).ignored)
    }

    @Test fun globFormsBehaveLikeTheSpec() {
        val set = IgnoreRules.layered("**/_previews/\nneogeo/**\n[!a-c]x.bin\nweird[.bin\na/**/b.txt", "", builtIn = false)
        assertTrue(set.check("snes/deep/er/_previews/p.png", false).ignored)
        assertTrue(set.check("neogeo/sub/x.zip", false).ignored)
        assertTrue(set.check("gb/dx.bin", false).ignored)
        assertFalse(set.check("gb/bx.bin", false).ignored)
        assertTrue(set.check("gb/weird[.bin", false).ignored)
        assertTrue(set.check("a/b.txt", false).ignored)
        assertTrue(set.check("a/q/r/b.txt", false).ignored)
    }

    @Test fun explainWritesTheTestLineSentences() {
        val set = IgnoreRules.layered("ps2/\n*.sav", "")
        assertEquals("psx/Game.sav: skipped by server rule line 2 (*.sav)", set.explain("psx/Game.sav"))
        assertEquals(
            "ps2/keep.iso: skipped because folder ps2 is skipped by server rule line 1 (ps2/). " +
                "A ! rule cannot bring back a file inside a skipped folder; use ps2/* instead.",
            set.explain("slot-roms\\ps2\\keep.iso"),
        )
        assertEquals("gba/Game.gba: kept (no rule matches)", set.explain("gba/Game.gba"))
        assertEquals("_devices/x: skipped (reserved for slot)", set.explain("_devices/x"))
        val dev = IgnoreRules.layered("/ps2/*", "!/ps2/*.iso")
        assertEquals("ps2/keep.iso: kept: device rule line 1 (!/ps2/*.iso) brings it back", dev.explain("ps2/keep.iso"))
        assertEquals("gba/Thumbs.db: skipped by built-in rule line 2 (Thumbs.db)", set.explain("gba/Thumbs.db"))
        assertEquals(set.check("ps2/sub", true).ignored, set.explain("ps2/sub/").contains("skipped"))
        assertEquals("server:2 *.sav", set.matchedRule("a/b.sav", false)?.label())
    }

    private fun tree(): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val systems = listOf("psx", "ps2", "snes", "gba", "neogeo", "_devices", "_requests")
        var n = 0
        for (s in systems) {
            for (a in 0 until 5) {
                out.add("$s/Dir $a" to true)
                for (b in 0 until 5) {
                    out.add("$s/Dir $a/sub$b" to true)
                    for (c in 0 until 5) {
                        val ext = listOf("chd", "sav", "iso", "tmp", "gba")[(n++) % 5]
                        out.add("$s/Dir $a/sub$b/Game $c.$ext" to false)
                    }
                }
                out.add("$s/Dir $a/Thumbs.db" to false)
            }
            out.add("$s/_to_delete/old.iso" to false)
        }
        return out
    }

    @Test fun memoisedFolderChecksEqualSingleChecksOverAThousandPaths() {
        val set = IgnoreRules.layered("*.sav\n/ps2/Dir 1/\nsub3/\n/neogeo/*\n", "!/neogeo/Dir 2/**\n*.gba")
        val paths = tree()
        assertTrue(paths.size >= 1000)
        val session = set.session()
        val batch = set.checkAll(paths)
        for ((i, p) in paths.withIndex()) {
            val single = set.check(p.first, p.second)
            val memo = session.check(p.first, p.second)
            assertEquals(p.first, single, memo)
            assertEquals(p.first, single, batch[i])
        }
        assertTrue(batch.any { it.ignored })
        assertTrue(batch.any { !it.ignored })
    }

    @Test fun twoThousandRulesCheckFiftyThousandPathsInTime() {
        val sb = StringBuilder()
        for (i in 0 until 1000) sb.append("Junk Name $i.rom\n")
        for (i in 0 until 600) sb.append("*.x$i\n")
        for (i in 0 until 300) sb.append("/sys$i/*/skip?.bin\n")
        for (i in 0 until 100) sb.append("**/tmp$i/\n")
        val set = IgnoreRules.layered(sb.toString(), "")
        assertTrue(set.rules.size >= 2000)
        val session = set.session()
        val t0 = System.nanoTime()
        var ignored = 0
        for (i in 0 until 50000) {
            val path = "sys${i % 50}/Folder ${i % 40}/Game $i.${if (i % 7 == 0) "x5" else "chd"}"
            if (session.check(path, false).ignored) ignored++
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 10_000)
        assertTrue(ignored > 0)
    }
}
