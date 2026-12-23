package fyi.slot.konkr

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RomCopiesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val card = "content://x/tree/1234-5678%3AROMs"
    private val inside = "content://x/tree/primary%3AROMs"
    private val roots = listOf(card, inside)

    private fun uri(root: String, path: String) = "$root/document/" + root.substringAfter("/tree/") + "%2F" + path.replace("/", "%2F")
    private fun game(uri: String, content: String = "same", title: String = "Game", platform: String = "GBA") =
        JSONObject().put("uri", uri).put("title", title).put("platform", platform).put("content", content)

    private val same: (JSONObject, JSONObject) -> Boolean? = { a, b ->
        val (x, y) = a.getString("content") to b.getString("content")
        if ("?" in x + y) null else x == y
    }

    private fun mark(vararg games: JSONObject, before: JSONArray? = null) = RomCopies.mark(JSONArray(games.toList()), before, roots, same)
    private fun uris(all: JSONArray, hidden: Boolean = false) =
        RomCopies.part(all, hidden).let { p -> (0 until p.length()).map { p.getJSONObject(it).getString("uri") } }
    private fun entry(all: JSONArray, uri: String) = (0 until all.length()).map { all.getJSONObject(it) }.single { it.getString("uri") == uri }

    private val a = uri(card, "gba/Game.gba")
    private val b = uri(inside, "gba/Game.gba")

    @Test fun anIdenticalCopyHidesBehindTheOneInTheFirstFolderInWhateverOrderTheyWereFound() {
        for (games in listOf(arrayOf(game(a), game(b)), arrayOf(game(b), game(a)))) {
            val all = mark(*games)
            assertEquals(listOf(a), uris(all))
            assertEquals(listOf(b), uris(all, hidden = true))
            assertEquals(JSONArray(listOf(b)).toString(), entry(all, a).getJSONArray(RomCopies.COPIES).toString())
            assertFalse("alone on the shelf, it needs no folder", entry(all, a).has(RomCopies.COPY_FOLDER))
        }
    }

    @Test fun inOneFolderTheLessDeepOneShows() {
        val deep = uri(card, "gba/a/Game.gba")
        assertEquals(listOf(a), uris(mark(game(deep), game(a))))
    }

    @Test fun otherContentAnUnknownOneAnotherNameOrSystemAllShow() {
        val all = mark(game(a, "v1"), game(b, "v2"))
        assertEquals(setOf(a, b), uris(all).toSet())
        assertEquals("SD card", entry(all, a).getString(RomCopies.COPY_FOLDER))
        assertEquals("Internal storage", entry(all, b).getString(RomCopies.COPY_FOLDER))
        assertEquals(2, uris(mark(game(a), game(b, "?"))).size)
        val other = mark(game(a), game(b, title = "Other"), game(uri(inside, "gb/Game.gb"), platform = "GB"))
        assertEquals(3, uris(other).size)
        assertTrue(uris(other).none { entry(other, it).has(RomCopies.COPY_FOLDER) })
    }

    private fun unknown(all: JSONArray) = (0 until all.length()).map { all.getJSONObject(it) }
        .filter { it.optBoolean(RomCopies.UNCOMPARED) }.map { it.getString("uri") }.toSet()

    @Test fun copiesThatWereNotComparedSaySoUntilTheyAre() {
        val first = mark(game(a), game(b, "?"))
        assertEquals(setOf(a, b), unknown(first))
        assertEquals("the next scan could tell", emptySet<String>(), unknown(mark(game(a), game(b), before = first)))
        assertEquals("two versions are known to be two", emptySet<String>(), unknown(mark(game(a, "v1"), game(b, "v2"))))
        // The third is a copy of the first; only the second is not known.
        val c = uri(inside, "gba/hacks/Game.gba")
        val all = mark(game(a), game(b, "?"), game(c))
        assertEquals(setOf(a, b), unknown(all))
        assertEquals(a, entry(all, c).getString(RomCopies.COPY_OF))
    }

    @Test fun anIndexThatNoScanComparedNowSaysSoToo() {
        // As 3.2.0 stored it: no marks at all.
        assertEquals(setOf(a, b), unknown(RomCopies.unread(JSONArray(listOf(game(a), game(b), game(uri(card, "gba/Other.gba"), title = "Other"))))))
        val marked = RomCopies.unread(mark(game(a), game(b)))
        assertEquals("what an earlier scan found stands", emptySet<String>(), unknown(marked))
        assertEquals(a, entry(marked, b).getString(RomCopies.COPY_OF))
    }

    @Test fun twoVersionsWithACopyOfOne() {
        val c = uri(inside, "gba/hacks/Game.gba")
        val all = mark(game(a, "v1"), game(b, "v2"), game(c, "v1"))
        assertEquals(setOf(a, b), uris(all).toSet())
        assertEquals(a, entry(all, c).getString(RomCopies.COPY_OF))
    }

    @Test fun whenTheShownCopyIsGoneTheNextOneShowsAndKnowsIt() {
        val first = mark(game(a), game(b))
        val second = mark(game(b), before = first)
        assertEquals(listOf(b), uris(second))
        assertEquals(JSONArray(listOf(a)).toString(), entry(second, b).getJSONArray(RomCopies.COPIES).toString())
        assertEquals(listOf(b to a), RomCopies.newPairs(first, second))
        // Still so after the next scan, and it is not told again.
        val third = mark(game(b), before = second)
        assertEquals(second.toString(), third.toString())
        assertTrue(RomCopies.newPairs(second, third).isEmpty())
        // It comes back: first again, and nothing points at itself.
        val back = mark(game(b), game(a), before = third)
        assertEquals(listOf(a), uris(back))
        assertEquals(JSONArray(listOf(b)).toString(), entry(back, a).getJSONArray(RomCopies.COPIES).toString())
    }

    @Test fun aCopyThatIsChangedShowsAgainOnItsOwn() {
        val all = mark(game(a), game(b, "patched"), before = mark(game(a), game(b)))
        assertEquals(setOf(a, b), uris(all).toSet())
        assertFalse(entry(all, a).has(RomCopies.COPIES))
    }

    @Test fun theNearestFolderThatDiffersIsNamed() {
        assertEquals(listOf("gba", "hacks"), RomCopies.folderNames(listOf(a, uri(card, "gba/hacks/Game.gba"))))
        assertEquals(listOf("A+B", "C"), RomCopies.folderNames(listOf(uri(card, "A+B/x/G.gba"), uri(card, "C/x/G.gba"))))
        assertEquals(listOf("SD card", "Internal storage"), RomCopies.folderNames(listOf(a, b)))
    }

    // --- the content --------------------------------------------------------------------------------

    private inner class Disk : RomContent.Files {
        val files = HashMap<String, ByteArray>()
        var opened = 0
        var broken = false
        override fun stat(uri: String) = files[uri]?.let { RomContent.Stat(it.size.toLong(), 5L) }
        override fun open(uri: String): java.io.InputStream {
            opened++
            if (broken) throw IOException("no card")
            return files.getValue(uri).inputStream()
        }
        override fun read(uri: String, offset: Long, length: Int) =
            files.getValue(uri).let { it.copyOfRange(offset.toInt(), minOf(it.size, offset.toInt() + length)) }
        override fun beside(uri: String, path: String) = uri.substringBeforeLast('/') + "/" + path
        fun game(uri: String, modified: Long = 5L) =
            JSONObject().put("uri", uri).put("filename", uri.substringAfterLast('/')).put("size", files.getValue(uri).size).put("modified", modified)
    }

    private val disk = Disk()
    private val cache by lazy { File(tmp.root, "rom-copies.tsv") }
    private fun content(budget: Long = 8_000L, clock: () -> Long = { 0L }) = RomContent(cache, disk, budget, clock)

    @Test fun sizesFirstThenTheBytesAndOnlyOnce() {
        disk.files += mapOf("a/G.gba" to byteArrayOf(1, 2), "b/G.gba" to byteArrayOf(1, 2), "c/G.gba" to byteArrayOf(1, 3), "d/G.gba" to byteArrayOf(1))
        val c = content()
        assertEquals(false, c.same(disk.game("a/G.gba"), disk.game("d/G.gba")))
        assertEquals("another size is not read", 0, disk.opened)
        assertEquals(true, c.same(disk.game("a/G.gba"), disk.game("b/G.gba")))
        assertEquals(false, c.same(disk.game("a/G.gba"), disk.game("c/G.gba")))
        c.save()
        val read = disk.opened
        assertEquals(true, content().same(disk.game("a/G.gba"), disk.game("b/G.gba")))
        assertEquals("kept from the last scan", read, disk.opened)
        content().same(disk.game("a/G.gba", modified = 6L), disk.game("b/G.gba"))
        assertEquals("a changed file is read again", read + 1, disk.opened)
    }

    @Test fun withoutFileDatesNoOtherScanIsAskedForAgainAndAgain() {
        disk.files += mapOf("a/G.gba" to byteArrayOf(1), "b/G.gba" to byteArrayOf(1), "c/G.gba" to byteArrayOf(1))
        var now = 0L
        val c = content(budget = 1L) { now++ }
        c.same(disk.game("a/G.gba", modified = -1L), disk.game("b/G.gba", modified = -1L))
        assertTrue(c.unfinished)
        assertEquals("nothing that the next scan could use", 0, c.compared)
    }

    @Test fun whatCannotBeReadIsNotTheSame() {
        disk.files += mapOf("a/G.gba" to byteArrayOf(1), "b/G.gba" to byteArrayOf(1))
        disk.broken = true
        assertNull(content().same(disk.game("a/G.gba"), disk.game("b/G.gba")))
    }

    @Test fun aCueSheetIsComparedWithItsTracks() {
        val sheet = "FILE \"G (Track 1).bin\" BINARY\n  TRACK 01 MODE2/2352\n".toByteArray()
        for (d in listOf("a", "b", "c", "e")) disk.files["$d/G.cue"] = sheet
        disk.files += mapOf("a/G (Track 1).bin" to byteArrayOf(1, 1), "b/G (Track 1).bin" to byteArrayOf(1, 1), "c/G (Track 1).bin" to byteArrayOf(1, 2))
        val c = content()
        assertEquals(true, c.same(disk.game("a/G.cue"), disk.game("b/G.cue")))
        assertEquals(false, c.same(disk.game("a/G.cue"), disk.game("c/G.cue")))
        assertNull("a track is missing", c.same(disk.game("a/G.cue"), disk.game("e/G.cue")))
    }

    @Test fun aSetIsComparedDiscByDiscAndAPlaylistAloneIsUnknown() {
        for (d in listOf("a", "b", "c")) {
            disk.files["$d/G.m3u"] = byteArrayOf(9)
            disk.files["$d/1.chd"] = byteArrayOf(1)
            disk.files["$d/2.chd"] = byteArrayOf(if (d == "c") 3 else 2)
        }
        fun set(d: String) = disk.game("$d/G.m3u").put("discs", JSONArray(listOf("$d/1.chd", "$d/2.chd"))).put("disc_names", JSONArray(listOf("1.chd", "2.chd")))
        val c = content()
        assertEquals(true, c.same(set("a"), set("b")))
        assertEquals(false, c.same(set("a"), set("c")))
        assertNull(c.same(disk.game("a/G.m3u"), disk.game("b/G.m3u")))
        assertEquals(listOf("track 01.bin", "t2.raw"), RomContent.gdiFiles("2\n1 0 4 2352 \"track 01.bin\" 0\n2 600 0 2352 t2.raw 0\n"))
    }

    @Test fun aBigImageIsSampledAndTheTimeIsBounded() {
        val big = ByteArray(65 * 1024 * 1024)
        disk.files += mapOf("a/G.iso" to big, "b/G.iso" to big.copyOf(), "c/G.iso" to big.copyOf().also { it[it.size - 1] = 1 })
        val c = content()
        assertEquals(true, c.same(disk.game("a/G.iso"), disk.game("b/G.iso")))
        assertEquals(false, c.same(disk.game("a/G.iso"), disk.game("c/G.iso")))
        assertEquals("never read whole", 0, disk.opened)

        disk.files += (1..3).flatMap { n -> listOf("a/$n.gba", "b/$n.gba").map { it to byteArrayOf(n.toByte()) } }
        var now = 0L
        fun pass() = content(budget = 15L) { now.also { now += 5 } }.let { r ->
            (1..3).map { r.same(disk.game("a/$it.gba"), disk.game("b/$it.gba")) }.also { r.save() } to r.unfinished
        }
        val first = pass()
        assertTrue(first.second && first.first.first() == true && first.first.last() == null)
        assertEquals("the next scan goes on from there", listOf(true, true, true) to false, pass())
    }
}
