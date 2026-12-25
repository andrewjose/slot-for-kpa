package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageCursor
import fyi.slot.konkr.ui.PageInput
import fyi.slot.konkr.ui.PageSurface
import fyi.slot.konkr.ui.RowKind
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageSession
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Delete a ROM from the shelf (docs/test21-spec/SPEC.md 2.6). */
class RomDeleteTest {
    @get:Rule val tmp = TemporaryFolder()

    private val tree = "content://docs/tree/primary%3AROMs"
    private fun uri(path: String) = "$tree/document/primary%3AROMs%2F" + path.replace("/", "%2F").replace(" ", "%20")

    /** A ROM folder in memory: path to text (or any bytes). */
    private inner class Disk(vararg files: Pair<String, String>) : RomDeleteSource {
        val files = linkedMapOf(*files)
        val sizes = HashMap<String, Long>()
        val folders = HashSet<String>()
        val unlisted = HashSet<String>()
        val unreadable = HashSet<String>()
        val raw = HashMap<String, ByteArray>()
        private fun pathOf(uri: String) = files.keys.firstOrNull { uri(it) == uri } ?: folders.firstOrNull { uri(it) == uri }
        override fun folderOf(uri: String): String? =
            uri.substringAfter("/document/").split("%2F").dropLast(1).drop(1).joinToString("/")
        fun doc(p: String) = RomDoc(uri(p), p.substringAfterLast('/'), sizes[p] ?: files.getValue(p).length.toLong(), 7L)
        override fun list(folder: String): List<RomDoc>? = if (folder.startsWith("content:")) list(pathOf(folder)!!) else
            if (folder in unlisted) null else files.keys.filter { it.substringBeforeLast('/') == folder }.map { doc(it) } +
                folders.filter { it.substringBeforeLast('/') == folder }.map { RomDoc(uri(it), it.substringAfterLast('/'), 0L, 0L, dir = true) }
        override fun read(file: RomDoc): ByteArray? {
            val p = pathOf(file.uri) ?: return null
            return if (p in unreadable) null else raw[p] ?: files.getValue(p).toByteArray()
        }
    }

    private fun cart(path: String, discs: List<String> = emptyList(), copyOf: String? = null, size: Long = -1L) =
        RomDeleteCart(uri(path), path.substringAfterLast('/').substringBeforeLast('.'), path.substringAfterLast('/'), "PSX",
            discs.map { uri(it) }, copyOf?.let { uri(it) }.orEmpty(), size, 7L)

    private fun paths(work: RomDeleteWork): List<String> = when (work) {
        is RomDeleteWork.Ready -> work.files.map { RomDelete.place(it.doc.uri).removePrefix("primary:roms/") }
        is RomDeleteWork.Refused -> throw AssertionError("refused: " + work.why)
    }

    private fun why(work: RomDeleteWork): String = (work as RomDeleteWork.Refused).why

    private fun files(disk: Disk, cart: RomDeleteCart, vararg others: RomDeleteCart) =
        paths(RomDelete.work(listOf(cart), listOf(cart) + others, disk))

    // ------------------------------------------------------------------------------------------ which files

    @Test fun aSingleFileGoesAlone() {
        val d = Disk("gba/A.gba" to "a", "gba/B.gba" to "b", "gba/A.srm" to "s", "gba/A.png" to "p")
        assertEquals(listOf("gba/a.gba"), files(d, cart("gba/A.gba"), cart("gba/B.gba")))
    }

    @Test fun aCueGoesAfterItsBins() {
        val d = Disk("psx/G.cue" to "FILE \"G (Track 1).bin\" BINARY\nFILE \"G (Track 2).bin\" BINARY\n",
            "psx/G (Track 1).bin" to "1", "psx/G (Track 2).bin" to "2", "psx/Other.bin" to "x")
        assertEquals(listOf("psx/g (track 1).bin", "psx/g (track 2).bin", "psx/g.cue"), files(d, cart("psx/G.cue")))
    }

    @Test fun aGdiTakesItsTracks() {
        val d = Disk("dc/G.gdi" to "2\n1 0 4 2352 track01.bin 0\n2 600 0 2352 \"track 02.raw\" 0\n",
            "dc/track01.bin" to "1", "dc/track 02.raw" to "2", "dc/track03.bin" to "3")
        assertEquals(listOf("dc/track 02.raw", "dc/track01.bin", "dc/g.gdi"), files(d, cart("dc/G.gdi")))
    }

    @Test fun aCcdTakesItsImageAndACueBesideItIsTheSameGame() {
        val d = Disk("saturn/G.ccd" to "x", "saturn/G.img" to "i", "saturn/G.sub" to "s")
        assertEquals(listOf("saturn/g.img", "saturn/g.sub", "saturn/g.ccd"), files(d, cart("saturn/G.ccd")))
        val both = Disk("psx/G.ccd" to "x", "psx/G.img" to "i", "psx/G.sub" to "s", "psx/G.cue" to "FILE \"G.img\" BINARY")
        assertEquals(listOf("psx/g.img", "psx/g.sub", "psx/g.ccd", "psx/g.cue"), files(both, cart("psx/G.cue")))
        // both on the shelf: the other one keeps what it needs
        assertEquals(listOf("psx/g.cue"), files(both, cart("psx/G.cue"), cart("psx/G.ccd")))
    }

    @Test fun aPlaylistTakesItsHiddenDiscsAndGoesLast() {
        val d = Disk("psx/G.m3u" to ".d/G (Disc 1).cue\n.d/G (Disc 2).chd\n", "psx/.d/G (Disc 1).cue" to "FILE \"G1.bin\" BINARY",
            "psx/.d/G1.bin" to "1", "psx/.d/G (Disc 2).chd" to "2", "psx/.d/H.chd" to "h")
        assertEquals(listOf("psx/.d/g1.bin", "psx/.d/g (disc 2).chd", "psx/.d/g (disc 1).cue", "psx/g.m3u"),
            files(d, cart("psx/G.m3u", listOf("psx/.d/G (Disc 1).cue", "psx/.d/G (Disc 2).chd"))))
    }

    @Test fun discsWithoutAPlaylistGoAndTheFirstOneIsLast() {
        val discs = (1..4).map { "psx/G (Disc $it).chd" }
        val d = Disk(*(discs + "psx/G (Disc 1).png" + "psx/G (Disc 1).srm").map { it to "x" }.toTypedArray())
        assertEquals(listOf(2, 3, 4, 1).map { "psx/g (disc $it).chd" }, files(d, cart(discs[0], discs)))
    }

    @Test fun anotherCartsDiscStays() {
        // the library shows these two on their own; only the names look like one game
        val d = Disk("dc/G (Disc 1).cdi" to "1", "dc/G (Disc 2).cdi" to "2")
        assertEquals(listOf("dc/g (disc 1).cdi"), files(d, cart("dc/G (Disc 1).cdi"), cart("dc/G (Disc 2).cdi")))
        // two playlists with a disc in common
        val m = Disk("psx/A.m3u" to "1.chd\n2.chd", "psx/B.m3u" to "2.chd\n3.chd", "psx/1.chd" to "1", "psx/2.chd" to "2", "psx/3.chd" to "3")
        assertEquals(listOf("psx/1.chd", "psx/a.m3u"),
            files(m, cart("psx/A.m3u", listOf("psx/1.chd", "psx/2.chd")), cart("psx/B.m3u", listOf("psx/2.chd", "psx/3.chd"))))
    }

    @Test fun aBinSharedByTwoCuesStays() {
        val d = Disk("psx/A.cue" to "FILE \"s.bin\" BINARY\nFILE \"a.bin\" BINARY", "psx/B.cue" to "FILE \"s.bin\" BINARY",
            "psx/s.bin" to "s", "psx/a.bin" to "a")
        assertEquals(listOf("psx/a.bin", "psx/a.cue"), files(d, cart("psx/A.cue"), cart("psx/B.cue")))
        assertEquals(listOf("psx/b.cue"), files(d, cart("psx/B.cue"), cart("psx/A.cue")))
        // the other cue is not on the shelf: it counts all the same
        assertEquals(listOf("psx/a.bin", "psx/a.cue"), files(d, cart("psx/A.cue")))
    }

    @Test fun aPlaylistOfSeveralGamesBringsNoneAlong() {
        val d = Disk("dc/All.m3u" to "A.cue\nB.cue", "dc/A.cue" to "FILE \"A.bin\" BINARY", "dc/A.bin" to "a",
            "dc/B.cue" to "FILE \"B.bin\" BINARY", "dc/B.bin" to "b")
        // B is not in the library's index
        assertEquals(listOf("dc/a.bin", "dc/a.cue"), files(d, cart("dc/A.cue")))
        // nor does the cart's own playlist, when it names a game the library did not see in it
        assertEquals(listOf("dc/a.bin", "dc/a.cue", "dc/all.m3u"), files(d, cart("dc/All.m3u", listOf("dc/A.cue"))))
        // one that names nothing else goes with the game
        d.files["dc/All.m3u"] = "A.cue"
        assertEquals(listOf("dc/a.bin", "dc/all.m3u", "dc/a.cue"), files(d, cart("dc/A.cue")))
    }

    @Test fun aSaveNamedInASheetStays() {
        val d = Disk("psx/G.cue" to "FILE \"G.bin\" BINARY\nFILE \"G.srm\" BINARY\nFILE \"G.state1\" BINARY\nFILE \"card.mcd\" BINARY",
            "psx/G.bin" to "1", "psx/G.srm" to "save", "psx/G.state1" to "state", "psx/card.mcd" to "card")
        assertEquals(listOf("psx/g.bin", "psx/g.cue"), files(d, cart("psx/G.cue")))
    }

    @Test fun whatCantBeReadRefuses() {
        val d = Disk("psx/G.chd" to "1", "psx/X.cue" to "FILE \"X.bin\" BINARY")
        val g = cart("psx/G.chd")
        d.unreadable.add("psx/X.cue")
        assertTrue(why(RomDelete.work(listOf(g), listOf(g), d)).contains("X.cue"))
        d.unreadable.clear()
        d.sizes["psx/X.cue"] = RomDelete.MAX_SHEET + 1
        assertTrue(why(RomDelete.work(listOf(g), listOf(g), d)).contains("X.cue"))
        d.sizes.clear()
        d.unlisted.add("psx")
        assertEquals(RomDelete.NOT_LISTED, why(RomDelete.work(listOf(g), listOf(g), d)))
        d.unlisted.clear()
        assertEquals(RomDelete.GONE, why(RomDelete.work(listOf(cart("psx/No.chd")), emptyList(), d)))
        d.folders.add("psx/Dir.chd")
        assertEquals(RomDelete.IS_FOLDER, why(RomDelete.work(listOf(cart("psx/Dir.chd")), emptyList(), d)))
    }

    @Test fun aSheetInAnUnknownEncodingRefusesOnlyWhenItMatters() {
        val d = Disk("psx/G.cue" to "FILE \"G.bin\" BINARY", "psx/G.bin" to "1", "psx/H.cue" to "", "psx/I.chd" to "i")
        d.raw["psx/H.cue"] = "FILE \"".toByteArray() + byteArrayOf(0x83.toByte(), 0x50) + ".bin\" BINARY".toByteArray()
        assertTrue(why(RomDelete.work(listOf(cart("psx/G.cue")), emptyList(), d)).contains("H.cue"))
        assertEquals(listOf("psx/i.chd"), files(d, cart("psx/I.chd")))
        d.raw["psx/H.cue"] = "FILE \"H.bin\"".toByteArray(Charsets.UTF_16)
        assertTrue(why(RomDelete.work(listOf(cart("psx/G.cue")), emptyList(), d)).contains("H.cue"))
    }

    // ------------------------------------------------------------------------------------------ copies

    private val shown = cart("nes/G.nes", size = 1L)
    private val hidden = cart("famicom/G.nes", copyOf = "nes/G.nes", size = 1L)
    private val otherVersion = cart("more/G.nes")
    private val library = listOf(shown, otherVersion, hidden)
    private fun copiesDisk() = Disk("nes/G.nes" to "x", "famicom/G.nes" to "x", "more/G.nes" to "other")

    @Test fun copiesAreTheIdenticalOnesTheShelfsFirst() {
        assertEquals(listOf(shown, hidden), RomDelete.copies(library, shown.uri))
        assertEquals(listOf(otherVersion), RomDelete.copies(library, otherVersion.uri))
        assertTrue(RomDelete.copies(library, uri("nes/No.nes")).isEmpty())
        val json = JSONArray("""[{"uri":"a","title":"T","filename":"T.m3u","platform":"PSX","discs":["d"],"size":3,"modified":4},{"uri":"b","copy_of":"a"}]""")
        assertEquals(listOf(RomDeleteCart("a", "T", "T.m3u", "PSX", listOf("d"), "", 3, 4), RomDeleteCart("b", "", "", "", copyOf = "a")),
            RomDelete.library(json))
    }

    @Test fun onlyTheChosenCopiesGo() {
        val d = copiesDisk()
        assertEquals(listOf("nes/g.nes"), paths(RomDelete.work(listOf(shown), library, d)))
        assertEquals(listOf("famicom/g.nes"), paths(RomDelete.work(listOf(hidden), library, d)))
        // the shelf's own goes last
        assertEquals(listOf("famicom/g.nes", "nes/g.nes"), paths(RomDelete.work(listOf(shown, hidden), library, d)))
    }

    @Test fun aCopyIsTheWholeSetInItsFolder() {
        val cue = "FILE \"G.bin\" BINARY"
        val d = Disk("a/G.cue" to cue, "a/G.bin" to "1", "b/G.cue" to cue, "b/G.bin" to "1")
        val a = cart("a/G.cue")
        val b = cart("b/G.cue", copyOf = "a/G.cue")
        assertEquals(listOf("b/g.bin", "b/g.cue"), paths(RomDelete.work(listOf(b), listOf(a, b), d)))
        assertEquals(listOf("b/g.bin", "b/g.cue", "a/g.bin", "a/g.cue"), paths(RomDelete.work(listOf(a, b), listOf(a, b), d)))
    }

    @Test fun aCopyStaysOnlyWhenItIsThereAndUnchanged() {
        val d = copiesDisk()
        assertTrue(RomDelete.stays(hidden, library, d))
        assertFalse(RomDelete.stays(hidden.copy(modified = 6L), library, d))
        d.files["famicom/G.nes"] = "patched"
        assertFalse(RomDelete.stays(hidden, library, d))
        d.files.remove("famicom/G.nes")
        assertFalse(RomDelete.stays(hidden, library, d))
    }

    @Test fun aCopyWithAMissingTrackDoesNotStay() {
        val cue = "FILE \"G.bin\" BINARY"
        val d = Disk("a/G.cue" to cue, "a/G.bin" to "1", "b/G.cue" to cue, "b/G.bin" to "1")
        val a = cart("a/G.cue", size = cue.length.toLong())
        val b = cart("b/G.cue", copyOf = "a/G.cue", size = cue.length.toLong())
        val lib = listOf(a, b)
        val going = setOf("primary:roms/a/g.cue", "primary:roms/a/g.bin")
        assertTrue(RomDelete.stays(b, lib, d, going))
        assertEquals(null, RomDelete.stayedAway(b.uri, lib, d, going))
        assertEquals(null, RomDelete.stayedAway(null, lib, d, going))
        d.sizes["b/G.bin"] = 0L
        assertFalse(RomDelete.stays(b, lib, d, going))
        d.files.remove("b/G.bin") // gone between the question and DELETE
        assertFalse(RomDelete.stays(b, lib, d, going))
        assertEquals(RomDelete.COPY_GONE, RomDelete.stayedAway(b.uri, lib, d, going))
        assertEquals(RomDelete.COPY_GONE, RomDelete.stayedAway(b.uri, listOf(a), d, going))
    }

    @Test fun aStayingCopysSheetsAreFollowedIntoFolders() {
        val list = ".d/G1.cue\n.d/G2.chd"
        val d = Disk("b/G.m3u" to list, "b/.d/G1.cue" to "FILE \"t/1.bin\" BINARY", "b/.d/t/1.bin" to "1", "b/.d/G2.chd" to "2")
        d.folders.addAll(listOf("b/.d", "b/.d/t"))
        val b = cart("b/G.m3u", listOf("b/.d/G1.cue", "b/.d/G2.chd"), size = list.length.toLong())
        assertTrue(RomDelete.stays(b, listOf(b), d))
        assertFalse(RomDelete.stays(b, listOf(b), d, setOf("primary:roms/b/.d/t/1.bin")))
        d.files.remove("b/.d/t/1.bin")
        assertFalse(RomDelete.stays(b, listOf(b), d))
    }

    @Test fun aFailureKeepsTheCartAndLeavesTheOtherCopiesAlone() {
        val cue = "FILE \"G.bin\" BINARY"
        val d = Disk("a/G.cue" to cue, "a/G.bin" to "1", "b/G.cue" to cue, "b/G.bin" to "1")
        val a = cart("a/G.cue")
        val b = cart("b/G.cue", copyOf = "a/G.cue")
        val all = (RomDelete.work(listOf(a, b), listOf(a, b), d) as RomDeleteWork.Ready).files
        val tried = ArrayList<String>()
        val gone = RomDelete.run(all) { tried.add(it.place); it.place != "primary:roms/a/g.bin" }
        assertEquals(listOf("primary:roms/b/g.bin", "primary:roms/b/g.cue"), gone.map { it.place })
        assertEquals("primary:roms/a/g.bin", tried.last())
        assertTrue(RomDelete.run(all) { throw IllegalStateException() }.isEmpty())
    }

    @Test fun anyChangeSinceTheQuestionIsSeen() {
        val d = copiesDisk()
        val before = (RomDelete.work(listOf(shown), library, d) as RomDeleteWork.Ready).files
        assertTrue(RomDelete.same(before, (RomDelete.work(listOf(shown), library, d) as RomDeleteWork.Ready).files))
        assertFalse(RomDelete.same(before, before.map { it.copy(doc = it.doc.copy(mtime = 8L)) }))
        assertFalse(RomDelete.same(before, before.map { it.copy(doc = it.doc.copy(size = 8L)) }))
        assertFalse(RomDelete.same(before, before + before.map { it.copy(doc = it.doc.copy(uri = uri("nes/H.nes"))) }))
    }

    @Test fun placesAreTheSameThroughEveryAddress() {
        val p = "primary:roms/nes/a b.nes"
        assertEquals(p, RomDelete.place(uri("nes/A b.nes")))
        assertEquals(p, RomDelete.place("content://docs/tree/primary%3AROMs%2Fnes/document/primary%3AROMs%2Fnes%2FA%20b.nes"))
        assertEquals(p, RomDelete.placeOfRef("/storage/emulated/0/ROMs/nes/A b.nes", "/storage/emulated/0"))
        assertEquals(p, RomDelete.placeOfRef("$tree\nnes/A b.nes", "/storage/emulated/0"))
        assertEquals("12ab-34cd:nes/a.nes", RomDelete.placeOfRef("/storage/12AB-34CD/nes/A.nes", "/storage/emulated/0"))
        assertEquals("12ab-34cd:nes/a.nes", RomDelete.placeOfRef("content://docs/tree/12AB-34CD%3A\nnes/A.nes", "/storage/emulated/0"))
    }

    // ------------------------------------------------------------------------------------------ the server's copy

    private fun server(vararg files: Triple<String, Long, String?>, complete: Boolean = true) = RomIndexData(complete, "",
        files.map { RomServerFile(it.first, it.second, it.third, "\"e\"", 1L, null, null) }, emptyList())

    private fun mapped(path: String?, size: Long = 1L, at: String = path ?: "x/G.nes", copy: Int = 0) = RomDeleteMapped(
        RomDeleteFile(RomDoc(uri(at), at.substringAfterLast('/'), size, 7L), copy), path?.let { RomLocalFile(it, size, 7L, "/r/$it") })

    private fun ask(data: RomIndexData?, vararg files: RomDeleteMapped, fresh: Boolean = true, configured: Boolean = true,
                    hash: String? = "sha256:a", moved: Boolean = false) =
        ServerCopy.of(configured, data, fresh, files.toList(), { hash }, { moved })

    @Test fun theSixAnswersOfTheServer() {
        val a = mapped("nes/G.nes")
        val b = mapped("nes/H.nes")
        assertEquals(RomServerCopy.SAFE, ask(server(Triple("nes/g.nes", 1L, "sha256:a")), a))
        assertEquals(RomServerCopy.DIFFERENT, ask(server(Triple("nes/G.nes", 1L, "sha256:b")), a))
        assertEquals(RomServerCopy.DIFFERENT, ask(server(Triple("nes/G.nes", 2L, "sha256:a")), a))
        assertEquals(RomServerCopy.PARTIAL, ask(server(Triple("nes/G.nes", 1L, "sha256:a")), a, b))
        assertEquals(RomServerCopy.PARTIAL, ask(server(Triple("nes/G.nes", 1L, "sha256:a")), a, mapped(null)))
        assertEquals(RomServerCopy.ONLY, ask(server(Triple("nes/Z.nes", 1L, "sha256:a")), a, b))
        assertEquals(RomServerCopy.UNCHECKED, ask(null, a))
        assertEquals(RomServerCopy.UNCHECKED, ask(server(Triple("nes/G.nes", 1L, "sha256:a")), a, fresh = false))
        assertEquals(RomServerCopy.UNCHECKED, ask(server(Triple("nes/G.nes", 1L, "sha256:a"), complete = false), a))
        assertEquals(RomServerCopy.NO_SERVER, ask(null, a, configured = false))
    }

    @Test fun nothingUnprovenCountsAsSafe() {
        val a = mapped("nes/G.nes")
        assertEquals(RomServerCopy.UNCHECKED, ask(server(Triple("nes/G.nes", 1L, null)), a))
        assertEquals(RomServerCopy.UNCHECKED, ask(server(Triple("nes/G.nes", 1L, "sha256:a")), a, hash = null))
        // a big file is hashed by samples: with another date than at its sync it may be a patched one
        assertEquals(RomServerCopy.SAFE, ask(server(Triple("nes/G.nes", 1L, "samp1:a")), a, hash = "samp1:a"))
        assertEquals(RomServerCopy.UNCHECKED, ask(server(Triple("nes/G.nes", 1L, "samp1:a")), a, hash = "samp1:a", moved = true))
    }

    @Test fun aTwinFolderAndAChosenCopyCount() {
        assertEquals(RomServerCopy.SAFE, ask(server(Triple("famicom/G.nes", 1L, "sha256:a")), mapped("nes/G.nes")))
        assertEquals(RomServerCopy.SAFE, ask(server(Triple("nes/G.nes", 1L, "sha256:a")), mapped("nes/G.nes"), mapped(null, at = "x/G.nes", copy = 1)))
    }

    // ------------------------------------------------------------------------------------------ records

    private val both = server(Triple("nes/G.nes", 1L, "sha256:a"), Triple("famicom/G.nes", 1L, "sha256:a"))
    private fun synced(path: String) = RomIndexEntry(path, "/r/$path", 1L, 7L, "sha256:a", "sha256:a", "downloaded", "2026-12-01T10:00:00Z")

    private fun plan(store: RomSyncStore, data: RomIndexData, get: Set<String>? = null, local: List<RomLocalFile> = emptyList()): RomPlan {
        val input = RomPlanInput(RomRun.AUTO, listOf("nes", "famicom"), data, local = local, state = store.loadIndex("s").value,
            removedHere = store.loadRemoved().value, modes = mapOf("nes" to RomMode.AUTO, "famicom" to RomMode.AUTO),
            pushAnswered = setOf("nes", "famicom"), localHash = { "sha256:a" })
        return if (get == null) RomSyncPlan.plan(input) else RomSyncPlan.planGet(input, get)
    }

    @Test fun autoSyncDoesNotFetchTheGameAgainAndGetStillDoes() {
        val store = RomSyncStore(tmp.newFolder())
        store.editIndex("s") { it.put(synced("nes/G.nes")); it.put(synced("nes/H.nes")); true }
        val m = mapped("nes/G.nes")
        val rec = RomDeleteRecords(listOf(m), both, emptySet())
        rec.before(store, "2026-12-24T10:00:00Z")
        // recorded before anything is deleted, the twin too
        assertTrue(store.loadRemoved().value.has("nes/G.nes") && store.loadRemoved().value.has("famicom/G.nes"))
        assertEquals("app", store.loadRemoved().value.paths.values.first().how)
        // harmless while the file is still there (a crash right here)
        assertEquals(0, plan(store, both, local = listOf(m.local!!)).count(RomOp.GET))
        assertEquals(RomClass.SAME, plan(store, both, local = listOf(m.local!!)).classOf("nes/G.nes"))
        assertEquals(setOf("nes/G.nes", "famicom/G.nes"), rec.after(store, listOf(m.file)).toSet())
        assertEquals(null, store.loadIndex("s").value.get("nes/G.nes"))
        assertNotEquals(null, store.loadIndex("s").value.get("nes/H.nes")?.base)

        val p = plan(store, both)
        assertEquals(RomClass.REMOVED_HERE, p.classOf("nes/G.nes"))
        assertEquals(RomClass.REMOVED_HERE, p.classOf("famicom/G.nes"))
        assertEquals(0, p.count(RomOp.GET) + p.count(RomOp.UPDATE) + p.count(RomOp.PUSH))
        val get = plan(store, both, get = setOf(both.units.first { it.primary == "nes/G.nes" }.id))
        assertEquals(listOf("nes/G.nes"), get.actions.filter { it.op == RomOp.GET }.map { it.path })
    }

    @Test fun aCopyThatStaysIsNotFetchedNextTo() {
        val store = RomSyncStore(tmp.newFolder())
        val m = mapped("nes/G.nes")
        val rec = RomDeleteRecords(listOf(m), both, setOf("famicom/g.nes"))
        rec.before(store, "t")
        rec.after(store, listOf(m.file))
        val p = plan(store, both, local = listOf(RomLocalFile("famicom/G.nes", 1L, 7L)))
        assertEquals(0, p.count(RomOp.GET) + p.count(RomOp.PUSH) + p.count(RomOp.NEEDS_YOU))
        // the staying file has the very same server path: nothing of it is touched
        val same = RomDeleteRecords(listOf(m), both, setOf("nes/g.nes"))
        assertTrue(same.all.isEmpty())
    }

    @Test fun aFailedFilesRecordIsTakenBackAndAnOlderOneIsNot() {
        val store = RomSyncStore(tmp.newFolder())
        store.editRemoved { it.record(RomRemovedEntry("nes/Old.nes", 1L, null, "before", "detected")); true }
        val gone = mapped("nes/G.nes")
        val failed = mapped("nes/H.nes")
        val old = mapped("nes/Old.nes")
        val rec = RomDeleteRecords(listOf(gone, failed, old, mapped(null)), both, emptySet())
        rec.before(store, "now")
        assertTrue(store.loadRemoved().value.has("nes/H.nes")) // not on the server: recorded as well
        rec.after(store, listOf(gone.file))
        val r = store.loadRemoved().value
        assertTrue(r.has("nes/G.nes") && r.has("famicom/G.nes"))
        assertFalse(r.has("nes/H.nes"))
        assertEquals("before", r.paths.getValue("nes/old.nes").removed)
    }

    // ------------------------------------------------------------------------------------------ pages

    private fun question(server: RomServerCopy, folders: Int = 1, copies: Int = 1, stays: String? = null, unsent: Boolean = false, shown: Boolean = true) =
        RomDeleteAsk("Game", 2, 2048L, (1..folders).map { "ROMs/f$it" }, copies, stays, shown, server, unsent)

    private fun ticks(vararg problems: String?) = RomDeleteTicks("Game", problems.mapIndexed { i, p ->
        RomDeleteChoice(cart("f$i/A game with quite a long file name (Europe).nes"), 1, 10L, i == 0, p) })

    @Test fun everyPageStartsOnCancelAndKeepsTheHouseRules() {
        val pages = RomServerCopy.values().flatMap { s -> listOf(question(s), question(s, 3, 3), question(s, 1, 2, "ROMs/x", true)) }
            .map { RomDeletePages.confirm(it) {} } + ticks(null, null).let { t -> t.flip(0); RomDeletePages.pick(t) {} } +
            RomDeletePages.pick(ticks(null, "no")) {} + RomDeletePages.pick(ticks("no", "no")) {}
        for (p in pages) {
            val c = p.content()
            assertEquals(emptyList<String>(), c.faults())
            assertEquals("CANCEL", c.rows[PageCursor.first(c).selected].label)
        }
        for (p in listOf(RomDeletePages.busy(RomDeletePages.CHECKING) {}, RomDeletePages.deleting(), RomDeletePages.message(RomDelete.GONE))) {
            assertEquals(emptyList<String>(), p.content().faults())
        }
    }

    @Test fun theQuestionSaysWhatIsLeft() {
        for (s in RomServerCopy.values()) {
            assertEquals(if (s == RomServerCopy.SAFE) "DELETE" else "DELETE ANYWAY", RomDeletePages.deleteLabel(question(s)))
            assertTrue(RomDeletePages.confirmText(question(s)).contains(RomDeletePages.serverLine(s)))
            // another copy stays: no only-copy warning
            val left = question(s, 1, 2, "ROMs/x")
            assertEquals("DELETE", RomDeletePages.deleteLabel(left))
            assertFalse(RomDeletePages.confirmText(left).contains(RomDeletePages.serverLine(s)))
            assertTrue(RomDeletePages.confirmText(left).contains("stays on this device: ROMs/x. It takes this one's place on the shelf."))
        }
        assertFalse(RomDeletePages.confirmText(question(RomServerCopy.ONLY, 1, 2, "ROMs/x", shown = false)).contains("place on the shelf"))
        assertEquals("DELETE ALL COPIES", RomDeletePages.deleteLabel(question(RomServerCopy.SAFE, 2, 2)))
        assertEquals("DELETE ANYWAY", RomDeletePages.deleteLabel(question(RomServerCopy.ONLY, 2, 2)))
        assertTrue(RomDeletePages.confirmText(question(RomServerCopy.ONLY, 2, 2)).contains("All 2 copies on this device are deleted."))
        assertTrue(RomDeletePages.confirmText(question(RomServerCopy.SAFE)).contains("Saves and save states are kept."))
        assertTrue(RomDeletePages.confirmText(question(RomServerCopy.SAFE, unsent = true)).contains("not in the cloud yet"))
        assertEquals("ROMs/nes", RomDeletePages.folderText(uri("nes/A.nes")))
        assertEquals("SD card, nes", RomDeletePages.folderText("content://d/tree/12AB-34CD%3A/document/12AB-34CD%3Anes%2FA.nes"))
    }

    private class Screen : PageSurface {
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {}
        override fun dismiss() {}
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {}
    }

    @Test fun tickingKeepsTheCursorAndDeleteNeedsATick() {
        val state = ticks(null, "READ ONLY", null)
        var asked: List<RomDeleteCart>? = null
        val s = SlotPageSession(Screen(), quietMs = 0L)
        s.open(RomDeletePages.pick(state) { asked = it })
        fun key() = s.content!!.rows[s.cursor!!.selected].key
        fun delete() = s.content!!.rows.first { it.kind == RowKind.DANGER }
        var t = 1_000L
        fun press(k: PageInput) { t += 1_000L; s.key(k, t) }

        assertEquals("CANCEL", key())
        assertEquals(0, state.count)
        assertEquals("DELETE (0)", delete().label)
        assertFalse(delete().selectable)
        assertEquals(RomDeletePages.TICK_FIRST, s.content!!.noteFor(null))
        press(PageInput.DOWN); press(PageInput.DOWN)
        assertEquals("copy:0", key())
        press(PageInput.A)
        assertEquals("copy:0", key())
        assertEquals("DELETE (1)", delete().label)
        assertTrue(delete().selectable)
        press(PageInput.A)
        assertEquals("copy:0", key())
        assertFalse(delete().selectable)
        press(PageInput.UP)
        assertEquals("all", key())
        press(PageInput.A)
        assertEquals("all", key())
        // the one that can't be deleted is never ticked
        assertEquals(listOf(true, false, true), (0..2).map { state.isTicked(it) })
        press(PageInput.A)
        assertEquals(0, state.count)
        press(PageInput.DOWN); press(PageInput.DOWN)
        assertEquals("copy:2", key())
        press(PageInput.A); press(PageInput.DOWN)
        assertEquals("delete", key())
        press(PageInput.A)
        assertEquals(listOf(state.items[2].cart), asked)
        press(PageInput.B)
        assertFalse(s.isShowing)
    }

    @Test fun bStopsTheWait() {
        var stopped = false
        val s = SlotPageSession(Screen(), quietMs = 0L)
        val page: SlotPage = RomDeletePages.busy("x") { stopped = true }
        s.open(page)
        s.key(PageInput.B, 5_000L)
        assertTrue(stopped)
        assertFalse(s.isCurrent(page))
    }
}
