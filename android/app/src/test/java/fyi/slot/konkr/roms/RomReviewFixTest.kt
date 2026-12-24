package fyi.slot.konkr.roms

import fyi.slot.konkr.Systems
import fyi.slot.konkr.saves.cloud.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The fixes after the 3.3.0 sync review (R1 to R4): other emulators' files, no rename unasked, old lists, big patched ROMs. */
class RomReviewFixTest {
    @get:Rule val tmp = TemporaryFolder()

    private val big = 100L * 1024 * 1024

    private fun sf(path: String, size: Long, hash: String? = "sha256:s", etag: String? = null, unit: String? = null) =
        RomServerFile(path, size, hash, etag, 0L, unit, null)

    private fun lf(path: String, size: Long, mtime: Long = 5L) = RomLocalFile(path, size, mtime)

    private fun entry(path: String, size: Long, base: String, mtime: Long = 5L, etag: String? = null, synced: String? = null) =
        RomIndexEntry(path, null, size, mtime, base, base, "downloaded", synced, etag)

    private fun state(vararg e: RomIndexEntry) = RomSyncIndex("https://pc").also { s -> e.forEach { s.put(it) } }

    private fun input(
        system: String, server: List<RomServerFile>, local: List<RomLocalFile>, state: RomSyncIndex = state(),
        run: RomRun = RomRun.AUTO, mode: RomMode = RomMode.AUTO, hashes: Map<String, String> = emptyMap(),
        confirm: Boolean = false, answered: Set<String> = setOf(system), localOnly: RomLocalOnly = RomLocalOnly(),
        sheets: Map<String, String> = emptyMap(), listingOk: Boolean = true, fetched: String? = null,
        ignore: IgnoreSet = IgnoreRules.deviceLayered("", ""), units: List<RomUnit> = emptyList(),
    ) = RomPlanInput(
        run = run, systems = listOf(system), index = RomIndexData(true, "", server, units), listingOk = listingOk, local = local,
        localSheets = sheets, state = state, localOnly = localOnly, pushAnswered = answered, ignore = ignore,
        modes = mapOf(system to mode), device = "odin3", localHash = { hashes[it.path] }, confirmConflicts = confirm,
        listingFetched = fetched)

    private fun RomPlan.ops() = actions.filter { it.op != RomOp.SKIP }.map { it.op to it.path }

    // ---------------------------------------------------------------------------------------------- R1: ignore list

    @Test fun otherEmulatorsFilesAreIgnoredByDefault() {
        val dev = IgnoreRules.deviceLayered("", "")
        for (f in listOf("gba/Game.sav", "gba/Game.SAV", "fds/Game.fds.sav", "gba/Game.ss1", "gba/Game.ss10", "gba/Game.sa1", "gba/Game.sgm",
            "n64/Game.eep", "n64/Game.sra", "n64/Game.fla", "n64/Game.mpk", "n64/Game.st0", "psx/card_1.mcd", "psx/Game.mc0",
            "ps2/Mcd001.ps2", "ps2/SLUS (0).p2s", "saturn/Game.bkr", "saturn/Game.bcr", "dreamcast/vmu_save_A1.bin",
            "gba/Game.cht", "gba/Hack.ips", "gba/Hack.bps", "gba/Hack.ups", "psp/Patch.xdelta",
            "psp/SAVEDATA/ULUS10000/DATA.BIN", "psp/PSP/PPSSPP_STATE/ULUS_1.ppst", "psp/savedata/x/ICON0.PNG", "snes/Game.000")) {
            assertTrue(f, dev.check(f, false).ignored)
        }
        assertFalse(IgnoreRules.deviceLayered("!*.ips", "").check("gba/Hack.ips", false).ignored)
        assertFalse(IgnoreRules.deviceLayered("", "!*.sav").check("gba/Game.sav", false).ignored)
    }

    @Test fun noDefaultRuleCatchesARomOrAPicture() {
        val dev = IgnoreRules.deviceLayered("", "")
        val romExt = Systems.ROM_EXTENSIONS + Systems.PS2_EXT + Systems.PSP_EXT + Systems.SATURN_EXT + Systems.DREAMCAST_EXT +
            Systems.TGCD_EXT + setOf("img", "sub", "raw", "wav", "flac", "ogg", "mp3", "ecm", "zip", "7z")
        for (shelf in RomSystems.SHELVES) for (x in romExt) assertFalse("$shelf .$x", dev.check("$shelf/Game (USA) v1.1.$x", false).ignored)
        for (f in listOf("pico-8/celeste.p8.png", "pico-8/celeste.p8", "gba/Game.png", "psx/Save the World.chd", "psx/Game (Track 02).bin")) {
            assertFalse(f, dev.check(f, false).ignored)
        }
    }

    // ------------------------------------------------------------------------------- R1 / R2: nothing renamed unasked

    @Test fun aRomChangedHereIsLeftAloneByEveryUnconfirmedPlan() {
        val server = listOf(sf("gbc/LADX.gbc", 10, "sha256:v13"))
        val local = listOf(lf("gbc/LADX.gbc", 10, mtime = 9L))
        val st = state(entry("gbc/LADX.gbc", 10, "sha256:v13"))
        val h = mapOf("gbc/LADX.gbc" to "sha256:v14")
        for ((run, mode) in listOf(RomRun.AUTO to RomMode.AUTO, RomRun.AUTO to RomMode.ON_DEMAND, RomRun.SYNC to RomMode.ON_DEMAND)) {
            val p = RomSyncPlan.plan(input("gbc", server, local, st, run, mode, h))
            assertEquals("$run $mode", listOf(RomOp.NEEDS_YOU to "gbc/LADX.gbc"), p.ops())
            assertEquals(RomClass.CHANGED_HERE, p.classOf("gbc/LADX.gbc"))
            assertEquals(listOf(RomNeedsYou("gbc/LADX.gbc", RomSyncPlan.CHANGED_REASON)), p.needsYou)
        }
        // Set Up From Server (Everything) and a request of another machine: an explicit get, not confirmed either
        val ids = input("gbc", server, local).index!!.units.map { it.id }.toSet()
        val got = RomSyncPlan.planGet(input("gbc", server, local, state(), hashes = h), ids)   // after a wipe: no base
        assertEquals(listOf(RomOp.NEEDS_YOU to "gbc/LADX.gbc"), got.ops())
        assertEquals(RomSyncPlan.DIFFERENT_REASON, got.needsYou.single().reason)
        // an old list says nothing
        assertTrue(RomSyncPlan.plan(input("gbc", server, local, st, hashes = h, listingOk = false)).ops().isEmpty())
    }

    @Test fun aSaveLikeFileBroughtBackByARuleIsNotRenamedEither() {
        val p = RomSyncPlan.plan(input("gba", listOf(sf("gba/Game.sav", 8, "sha256:old")), listOf(lf("gba/Game.sav", 8, 9L)),
            state(entry("gba/Game.sav", 8, "sha256:old")), hashes = mapOf("gba/Game.sav" to "sha256:new"),
            ignore = IgnoreRules.deviceLayered("", "!*.sav")))
        assertEquals(listOf(RomOp.NEEDS_YOU to "gba/Game.sav"), p.ops())
    }

    @Test fun aGameOfSeveralFilesThatNeedsYouIsLeftWhole() {
        val sheets = mapOf("psx/G/G.cue" to "FILE \"G1.bin\" BINARY\n  TRACK 01 MODE2/2352\nFILE \"Mine.bin\" BINARY\n  TRACK 02 AUDIO\n")
        val server = listOf(sf("psx/G/G.cue", 50, "sha256:cue2", unit = "u"), sf("psx/G/G1.bin", 90, "sha256:bin2", unit = "u"),
            sf("psx/G/G2.bin", 70, "sha256:t2", unit = "u"), sf("psx/Other.chd", 5))
        val unit = listOf(
            RomUnit("u", "psx", "G", "cue", "psx/G/G.cue", listOf("psx/G/G.cue", "psx/G/G1.bin", "psx/G/G2.bin"), emptyList()),
            RomUnit("o", "psx", "Other", "single", "psx/Other.chd", listOf("psx/Other.chd"), emptyList()))
        val st = state(entry("psx/G/G.cue", 50, "sha256:cue1"), entry("psx/G/G1.bin", 90, "sha256:bin1"))
        // the sheet changed here; G1.bin alone would be an update, G2.bin a download, Mine.bin an upload
        val p = RomSyncPlan.plan(input("psx", server, listOf(lf("psx/G/G.cue", 50, 9L), lf("psx/G/G1.bin", 90), lf("psx/G/Mine.bin", 3)), st,
            hashes = mapOf("psx/G/G.cue" to "sha256:mine", "psx/G/Mine.bin" to "sha256:m"), sheets = sheets, units = unit))
        assertEquals(setOf(RomOp.NEEDS_YOU to "psx/G/G.cue", RomOp.GET to "psx/Other.chd"), p.ops().toSet())
    }

    @Test fun anUntouchedCopyStillFollowsTheServer() {
        val p = RomSyncPlan.plan(input("gba", listOf(sf("gba/A.gba", 10, "sha256:v2")), listOf(lf("gba/A.gba", 10)),
            state(entry("gba/A.gba", 10, "sha256:v1"))))
        assertEquals(listOf(RomOp.UPDATE to "gba/A.gba"), p.ops())
    }

    @Test fun theDevicesCopyPutOnThePcBecomesTheNewBase() {
        val st = state(entry("gba/A.gba", 10, "sha256:v1"))
        val local = listOf(lf("gba/A.gba", 10, 9L))
        val p = RomSyncPlan.plan(input("gba", listOf(sf("gba/A.gba", 10, "sha256:v2", "\"e2\"")), local, st, hashes = mapOf("gba/A.gba" to "sha256:v2")))
        assertTrue(p.ops().isEmpty())
        assertTrue(RomSyncPlan.applyMatches(st, p, { local.single() }))
        assertEquals("sha256:v2", st.get("gba/A.gba")!!.base)
        assertEquals(9L, st.get("gba/A.gba")!!.mtime)
        // so the next build on the PC is an update again, not a question
        val next = RomSyncPlan.plan(input("gba", listOf(sf("gba/A.gba", 10, "sha256:v3")), local, st))
        assertEquals(listOf(RomOp.UPDATE to "gba/A.gba"), next.ops())
    }

    // ------------------------------------------------------------------------------ R2: the copy follows the upload answer

    private fun conflict(confirm: Boolean = true, answered: Set<String>, lo: RomLocalOnly = RomLocalOnly()) =
        input("gba", listOf(sf("gba/A.gba", 10, "sha256:srv")), listOf(lf("gba/A.gba", 12)), run = RomRun.SYNC,
            hashes = mapOf("gba/A.gba" to "sha256:mine"), confirm = confirm, answered = answered, localOnly = lo)

    @Test fun aConfirmedCopyIsUploadedOnlyAfterTheFirstUploadAnswer() {
        val copy = "gba/A (from odin3).gba"
        val open = RomSyncPlan.plan(conflict(answered = emptySet()))
        assertEquals(1, open.count(RomOp.CONFLICT))
        assertEquals(0, open.count(RomOp.PUSH))
        val ask = open.askFirstPush.single()
        assertEquals(listOf(copy), ask.files)

        val yes = RomSyncPlan.plan(conflict(answered = setOf("gba")))
        assertEquals(listOf(copy), yes.actions.filter { it.op == RomOp.PUSH }.map { it.path })
        assertTrue(yes.keepLocal.isEmpty())

        // "Keep on this device only": the copy stays here, in this plan and after the rename
        val lo = RomLocalOnly()
        val answered = HashSet<String>()
        RomSyncPlan.applyFirstPush(ask, RomSyncPlan.FirstPushAnswer.KEEP_LOCAL, lo, answered)
        val keep = RomSyncPlan.plan(conflict(answered = answered, lo = lo))
        assertEquals(0, keep.count(RomOp.PUSH))
        assertEquals(listOf(copy), keep.keepLocal)
        val after = RomSyncPlan.plan(input("gba", listOf(sf("gba/A.gba", 10, "sha256:srv")), listOf(lf(copy, 12)), localOnly = lo))
        assertEquals(RomClass.LOCAL_ONLY, after.classOf(copy))
    }

    @Test fun aCopyInASystemWithKeptFilesStaysHereAlsoAfterAGet() {
        val lo = RomLocalOnly().also { it.add("gba/Other.gba") }
        val inp = conflict(answered = setOf("gba"), lo = lo)
        val get = RomSyncPlan.planGet(inp, inp.index!!.units.map { it.id }.toSet())
        val copy = "gba/A (from odin3).gba"
        assertEquals(listOf(copy), get.keepLocal)
        val moved = get.actions.single { it.op == RomOp.CONFLICT }.moves
        assertFalse(RomSyncPlan.keepMoved(lo, get, emptyList()))      // the rename failed
        assertTrue(RomSyncPlan.keepMoved(lo, get, moved))
        assertTrue(lo.has(copy))
    }

    @Test fun theConfirmationSaysWhatHappensToTheNameAndTheSave() {
        val s = ServerLibraryModel.summary(RomSyncPlan.plan(conflict(answered = setOf("gba"))))
        assertTrue(s, s.startsWith("1 game differs here and on the server. This device's copy gets a new name"))
        assertTrue(s.contains("starts without a save"))
    }

    // ------------------------------------------------------------------------------------------ shown as needing them

    @Test fun whatNeedsYouIsStoredAndLeavesWhenDecided() {
        val store = MemoryKeyValueStore()
        RomSyncPrefs(store).needsYou = listOf(RomNeedsYou("gba/A.gba", "r1"), RomNeedsYou("psx/B.chd", "r2"))
        val prefs = RomSyncPrefs(store)
        prefs.addNeedsYou(listOf(RomNeedsYou("GBA/a.gba", "r3"), RomNeedsYou("nes/C.nes", "r4")))
        assertEquals(listOf("GBA/a.gba", "nes/C.nes", "psx/B.chd"), prefs.needsYou.map { it.path })
        prefs.decided(listOf("nes/c.nes", "psx/B.chd"))
        assertEquals(listOf(RomNeedsYou("GBA/a.gba", "r3")), prefs.needsYou)
        prefs.needsYou = emptyList()
        assertTrue(RomSyncPrefs(store).needsYou.isEmpty())
    }

    // ------------------------------------------------------------------------------------------------ R3: old lists

    @Test fun syncWantsAListThatWasJustRead() {
        val now = java.time.Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
        assertTrue(ServerLibraryModel.listForSync(true, "2026-12-23T11:58:00Z", now))
        assertFalse(ServerLibraryModel.listForSync(false, "2026-12-23T11:58:00Z", now))   // the refresh failed
        assertFalse(ServerLibraryModel.listForSync(true, "2026-12-23T11:50:00Z", now))
        assertFalse(ServerLibraryModel.listForSync(true, null, now))
    }

    @Test fun getWithAnOldListFetchesWhatIsMissingAndRenamesNothing() {
        val inp = input("gba", listOf(sf("gba/A.gba", 10, "sha256:srv"), sf("gba/New.gba", 4)), listOf(lf("gba/A.gba", 12)),
            run = RomRun.SYNC, hashes = mapOf("gba/A.gba" to "sha256:mine"), confirm = true, listingOk = false)
        val p = RomSyncPlan.planGet(inp, inp.index!!.units.map { it.id }.toSet())
        assertEquals(listOf(RomOp.GET to "gba/New.gba"), p.ops())
        assertEquals(RomClass.DEFERRED, p.classOf("gba/A.gba"))
    }

    // ------------------------------------------------- R4, N2: a big ROM with a new date on the PC (patched, or only copied)

    private fun isoInput(etag: String?, local: RomLocalFile, e: RomIndexEntry, fetched: String? = null, hash: String = "samp1:h",
                         run: RomRun = RomRun.AUTO, mode: RomMode = RomMode.AUTO, confirm: Boolean = false) =
        input("psp", listOf(sf("psp/G.iso", big, hash, etag, "u")), listOf(local), state(e), run = run, mode = mode,
            hashes = mapOf("psp/G.iso" to "samp1:h"), fetched = fetched, confirm = confirm,
            units = listOf(RomUnit("u", "psp", "single", "G", "psp/G.iso", listOf("psp/G.iso"), emptyList())))

    private fun iso(etag: String?, local: RomLocalFile, e: RomIndexEntry, fetched: String? = null) =
        RomSyncPlan.plan(isoInput(etag, local, e, fetched))

    @Test fun aBigRomThatOnlyHasANewDateOnThePcIsNeverFetchedUnasked() {
        val e = entry("psp/G.iso", big, "samp1:h", etag = "\"samp1-h-1-1\"")
        val here = lf("psp/G.iso", big)
        val tag = "\"samp1-h-1-2\""
        for (run in listOf(RomRun.AUTO, RomRun.SYNC)) for (mode in listOf(RomMode.AUTO, RomMode.ON_DEMAND)) for (confirm in listOf(false, true)) {
            val p = RomSyncPlan.plan(isoInput(tag, here, e, run = run, mode = mode, confirm = confirm))
            assertEquals("$run $mode $confirm", listOf(RomOp.NEEDS_YOU to "psp/G.iso"), p.ops())
            assertEquals(listOf(RomNeedsYou("psp/G.iso", RomSyncPlan.REDATED_REASON)), p.needsYou)
            assertEquals("the Server Library offers the update", RomClass.UPDATED_ON_SERVER, p.classOf("psp/G.iso"))
            assertTrue("the old ETag stays, or the next check would forget it", p.newEtags.isEmpty() && p.newBases.isEmpty())
        }
        // Get, in the Server Library or asked for on the PC: the file is fetched in place, nothing is renamed
        for (confirm in listOf(false, true)) {
            assertEquals(listOf(RomOp.UPDATE to "psp/G.iso"), RomSyncPlan.planGet(isoInput(tag, here, e, confirm = confirm), setOf("u")).ops())
        }
        // fetched: the new ETag is stored, nothing is left to say
        assertTrue(iso(tag, here, e.copy(etag = tag)).ops().isEmpty())
    }

    @Test fun aBigRomWithOtherContentOnThePcStillComesByItself() {
        val e = entry("psp/G.iso", big, "samp1:h", etag = "\"samp1-h-1-1\"")
        for (mode in listOf(RomMode.AUTO, RomMode.ON_DEMAND)) {
            val p = RomSyncPlan.plan(isoInput("\"samp1-n-1-2\"", lf("psp/G.iso", big), e, hash = "samp1:n", mode = mode))
            assertEquals(listOf(RomOp.UPDATE to "psp/G.iso"), p.ops())
        }
    }

    /** One track has a new date only: the game waits as a whole, and is listed once. */
    @Test fun aGameOfSeveralFilesWithANewDateWaitsAsAWhole() {
        val names = listOf("psx/G/G.cue", "psx/G/G (Track 1).bin", "psx/G/G (Track 2).bin")
        val unit = RomUnit("u", "psx", "cue", "G", names[0], names, emptyList())
        val server = listOf(sf(names[0], 50, "sha256:c", "\"c\"", "u"), sf(names[1], big, "samp1:1", "\"b1\"", "u"), sf(names[2], big, "samp1:2", "\"b2\"", "u"))
        val local = listOf(lf(names[0], 50), lf(names[1], big), lf(names[2], big))
        val st = state(entry(names[0], 50, "sha256:c", etag = "\"c\""), entry(names[1], big, "samp1:1", etag = "\"a1\""), entry(names[2], big, "samp1:2", etag = "\"a2\""))
        fun inp(srv: List<RomServerFile>, run: RomRun = RomRun.AUTO, confirm: Boolean = false, hashes: Map<String, String> = emptyMap()) =
            input("psx", srv, local, st, run = run, confirm = confirm, units = listOf(unit), hashes = hashes,
                sheets = mapOf(names[0] to "FILE \"G (Track 1).bin\" BINARY\nFILE \"G (Track 2).bin\" BINARY\n"))
        for (confirm in listOf(false, true)) {
            val p = RomSyncPlan.plan(inp(server, confirm = confirm))
            assertEquals(listOf(RomNeedsYou(names[0], RomSyncPlan.REDATED_REASON)), p.needsYou)
            assertEquals(1, p.ops().size)
            // the sheet changed as well: no half of it comes down
            val mixed = RomSyncPlan.plan(inp(listOf(sf(names[0], 51, "sha256:d", "\"d\"", "u")) + server.drop(1), confirm = confirm))
            assertEquals(listOf(RomOp.NEEDS_YOU), mixed.ops().map { it.first })
        }
        val get = RomSyncPlan.planGet(inp(server, confirm = true), setOf("u"))
        assertEquals(setOf(RomOp.UPDATE to names[1], RomOp.UPDATE to names[2]), get.ops().toSet())
        // the sheet was changed here: a confirmed Sync keeps both, and every file of the server's game comes
        val st2 = inp(server, RomRun.SYNC, confirm = true)
        val changed = RomSyncPlan.plan(input("psx", listOf(sf(names[0], 51, "sha256:d", "\"d\"", "u")) + server.drop(1),
            listOf(lf(names[0], 52, 9L)) + local.drop(1), st, run = RomRun.SYNC, confirm = true, units = listOf(unit),
            hashes = mapOf(names[0] to "sha256:mine"), sheets = st2.localSheets))
        assertEquals(1, changed.count(RomOp.CONFLICT))
        assertEquals(names.toSet(), changed.actions.filter { it.op == RomOp.GET }.map { it.path }.toSet())
        assertTrue(changed.needsYou.isEmpty())
    }

    @Test fun aPatchTheSampledHashMissesIsSeenByTheEtag() {
        val e = entry("psp/G.iso", big, "samp1:h", etag = "\"t1\"")
        assertEquals(listOf(RomNeedsYou("psp/G.iso", RomSyncPlan.REDATED_REASON)), iso("\"t2\"", lf("psp/G.iso", big), e).needsYou)
        assertEquals(RomClass.SAME, iso("\"t1\"", lf("psp/G.iso", big), e).classOf("psp/G.iso"))
        // patched here as well: the person decides
        assertEquals(listOf(RomNeedsYou("psp/G.iso", RomSyncPlan.REDATED_BOTH_REASON)), iso("\"t2\"", lf("psp/G.iso", big, 9L), e).needsYou)
        // a list from before the last sync of the file says nothing
        val late = e.copy(synced = "2026-12-23T12:00:00Z")
        assertEquals(RomClass.SAME, iso("\"t0\"", lf("psp/G.iso", big), late, "2026-12-23T11:59:00Z").classOf("psp/G.iso"))
        // a server that lists no ETag
        assertEquals(RomClass.SAME, iso(null, lf("psp/G.iso", big), e).classOf("psp/G.iso"))
    }

    @Test fun anEntryWithoutAnEtagTakesTheListedOneAndDownloadsNothing() {
        val st = state(entry("psp/G.iso", big, "samp1:h"))
        val old = iso("\"t1\"", lf("psp/G.iso", big), st.get("psp/G.iso")!!)
        assertTrue(old.ops().isEmpty())
        assertEquals(listOf(RomNewEtag("psp/G.iso", "\"t1\"")), old.newEtags)
        assertTrue(RomSyncPlan.applyMatches(st, old, { null }))
        assertEquals("\"t1\"", st.get("psp/G.iso")!!.etag)
        assertFalse(RomSyncPlan.applyMatches(st, old, { null }))
        assertEquals(listOf(RomOp.NEEDS_YOU to "psp/G.iso"), iso("\"t2\"", lf("psp/G.iso", big), st.get("psp/G.iso")!!).ops())
    }

    @Test fun theEtagIsStoredWithTheEntryAndGoesWithTheBase() {
        val store = RomSyncStore(tmp.newFolder("s"))
        RomIndexRecorder(store, "https://pc") { 0L }.record(
            RomQueueItem("q", "update", "psp/G.iso", null, big, "\"t2\"", "samp1:h", "/r/G.iso", state = RomQState.DONE), 7L)
        val idx = store.loadIndex("https://pc").value
        assertEquals("\"t2\"", idx.get("psp/G.iso")!!.etag)
        val again = RomSyncIndex.fromJson(RomJson.parse(RomJson.write(idx.toJson())))
        assertEquals("\"t2\"", again.get("psp/G.iso")!!.etag)
        again.clearBases()
        assertNull(again.get("psp/G.iso")!!.etag)
    }
}
