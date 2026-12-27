package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomSyncPlanTest {
    private fun sf(path: String, size: Long, hash: String? = "sha256:s", unit: String? = null) =
        RomServerFile(path, size, hash, null, 0L, unit, null)

    private fun lf(path: String, size: Long, mtime: Long = 1L) = RomLocalFile(path, size, mtime)

    private fun idx(vararg f: RomServerFile, complete: Boolean = true) = RomIndexData(complete, "", f.toList(), emptyList())

    private fun entry(path: String, size: Long, base: String?, origin: String = "downloaded", hash: String? = null) =
        RomIndexEntry(path, null, size, 0L, hash, base, origin, null)

    private fun state(vararg e: RomIndexEntry): RomSyncIndex {
        val s = RomSyncIndex("https://pc")
        for (x in e) s.put(x)
        return s
    }

    private fun input(
        systems: List<String>,
        index: RomIndexData?,
        local: List<RomLocalFile> = emptyList(),
        state: RomSyncIndex = RomSyncIndex("https://pc"),
        run: RomRun = RomRun.SYNC,
        removed: RomRemovedHere = RomRemovedHere(),
        localOnly: RomLocalOnly = RomLocalOnly(),
        answered: Set<String> = setOf("nes", "psx", "gba"),
        hashes: Map<String, String> = emptyMap(),
        sheets: Map<String, String> = emptyMap(),
        free: Long = -1L,
        listingOk: Boolean = true,
        roots: Map<String, RomRootStatus> = emptyMap(),
        units: List<RomUnit>? = null,
        ignore: IgnoreSet = IgnoreRules.layered("*.sav\n", ""),
    ) = RomPlanInput(
        run = run, systems = systems, index = index, listingOk = listingOk, local = local, localSheets = sheets,
        state = state, removedHere = removed, localOnly = localOnly, pushAnswered = answered, ignore = ignore,
        rootStatus = roots, localUnits = units, device = "odin3", freeBytes = free, localHash = { hashes[it.path] },
        confirmConflicts = true, // the Server Library's plans; RomReviewFixTest has the unconfirmed ones
    )

    @Test fun everyRowOfTheClassificationTable() {
        val removed = RomRemovedHere()
        removed.record(RomRemovedEntry("nes/a.nes", 1, null, "t", "app"))
        val only = RomLocalOnly().also { it.add("nes/i.nes") }
        val server = idx(
            sf("nes/a.nes", 5), sf("nes/b.nes", 5), sf("nes/c.nes", 5, "sha256:c"), sf("nes/d.nes", 5, null),
            sf("nes/e.nes", 10, "sha256:new"), sf("nes/f.nes", 10, "sha256:new"), sf("nes/g.nes", 10, "sha256:s"),
            sf("nes/k.sav", 3))
        val local = listOf(
            lf("nes/c.nes", 5), lf("nes/d.nes", 5), lf("nes/e.nes", 20), lf("nes/f.nes", 12), lf("nes/g.nes", 12),
            lf("nes/h.nes", 7), lf("nes/i.nes", 7), lf("nes/j.nes", 7), lf("nes/k.sav", 3))
        val st = state(entry("nes/e.nes", 20, "sha256:old"), entry("nes/f.nes", 12, "sha256:new"), entry("nes/h.nes", 7, "sha256:h"))
        val plan = RomSyncPlan.plan(input(listOf("nes"), server, local, st, removed = removed, localOnly = only,
            hashes = mapOf("nes/c.nes" to "sha256:c", "nes/d.nes" to "sha256:d", "nes/e.nes" to "sha256:old",
                "nes/f.nes" to "sha256:mine", "nes/g.nes" to "sha256:x")))
        fun c(p: String) = plan.classOf(p)
        assertEquals(RomClass.REMOVED_HERE, c("nes/a.nes"))
        assertEquals(RomClass.MISSING, c("nes/b.nes"))
        assertEquals(RomClass.SAME, c("nes/c.nes"))
        assertEquals(RomClass.SAME_UNVERIFIED, c("nes/d.nes"))
        assertEquals(RomClass.UPDATED_ON_SERVER, c("nes/e.nes"))
        assertEquals(RomClass.CHANGED_HERE, c("nes/f.nes"))
        assertEquals(RomClass.CONFLICT, c("nes/g.nes"))
        assertEquals(RomClass.GONE_FROM_SERVER, c("nes/h.nes"))
        assertEquals(RomClass.LOCAL_ONLY, c("nes/i.nes"))
        assertEquals(RomClass.NEW_HERE, c("nes/j.nes"))
        assertEquals(RomClass.IGNORED, c("nes/k.sav"))
        assertEquals(listOf("nes/h.nes"), plan.goneFromServer)
        assertEquals(listOf("nes/c.nes"), plan.newBases.map { it.path })
        fun ops(op: RomOp) = plan.actions.filter { it.op == op }.map { it.path }.sorted()
        assertEquals(listOf("nes/b.nes"), ops(RomOp.GET).filter { it == "nes/b.nes" })
        assertEquals(listOf("nes/e.nes"), ops(RomOp.UPDATE))
        assertEquals(listOf("nes/f.nes", "nes/g.nes"), ops(RomOp.CONFLICT))
        // "Keep on this device only" was answered for this system (i.nes): the conflict copies stay here too
        assertEquals(listOf("nes/j.nes"), ops(RomOp.PUSH))
        assertEquals(listOf("nes/f (from odin3).nes", "nes/g (from odin3).nes"), plan.keepLocal)
        assertEquals(listOf("nes/a.nes", "nes/k.sav"), ops(RomOp.SKIP))
        assertFalse(ops(RomOp.PUSH).contains("nes/i.nes"))
        assertFalse(ops(RomOp.PUSH).contains("nes/h.nes"))
        assertTrue(plan.actions.first { it.path == "nes/k.sav" }.reason.startsWith("ignored by server:1"))
    }

    @Test fun unitRollUp() {
        val server = idx(
            sf("psx/A (Disc 1).chd", 10), sf("psx/A (Disc 2).chd", 10),
            sf("psx/B (Disc 1).chd", 10), sf("psx/B (Disc 2).chd", 10),
            sf("psx/C (Disc 1).chd", 10), sf("psx/C (Disc 2).chd", 10))
        val local = listOf(lf("psx/B (Disc 1).chd", 10), lf("psx/C (Disc 1).chd", 10), lf("psx/C (Disc 2).chd", 10))
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, local, hashes = mapOf(
            "psx/B (Disc 1).chd" to "sha256:s", "psx/C (Disc 1).chd" to "sha256:s", "psx/C (Disc 2).chd" to "sha256:s")))
        val byTitle = server.units.associate { it.title to plan.unitRoll[it.id] }
        assertEquals(RomUnitRoll.MISSING, byTitle["A"])
        assertEquals(RomUnitRoll.INCOMPLETE, byTitle["B"])
        assertEquals(RomUnitRoll.SAME, byTitle["C"])
    }

    @Test fun incompleteOrFailedListingPlansNothingDestructive() {
        val server = idx(sf("nes/m.nes", 5, null), sf("nes/x.nes", 9, null), complete = false)
        val local = listOf(lf("nes/x.nes", 4), lf("nes/n.nes", 3), lf("nes/old.nes", 3))
        val st = state(entry("nes/old.nes", 3, "sha256:o"))
        val plan = RomSyncPlan.plan(input(listOf("nes"), server, local, st))
        assertEquals(RomClass.MISSING, plan.classOf("nes/m.nes"))
        assertEquals(RomClass.DEFERRED, plan.classOf("nes/x.nes"))
        assertEquals(RomClass.DEFERRED, plan.classOf("nes/old.nes"))
        assertEquals(RomClass.DEFERRED, plan.classOf("nes/n.nes"))
        assertEquals(listOf("nes/m.nes"), plan.actions.filter { it.op == RomOp.GET }.map { it.path })
        assertEquals(0, plan.count(RomOp.CONFLICT) + plan.count(RomOp.PUSH) + plan.count(RomOp.UPDATE))
        assertTrue(plan.goneFromServer.isEmpty())
        val failed = RomSyncPlan.plan(input(listOf("nes"), null, local, st))
        assertTrue(failed.actions.isEmpty())
        assertTrue(failed.notes.isNotEmpty())
    }

    @Test fun removedHereDetectionGuard() {
        val names = (1..4).map { "psx/G$it.chd" }
        val server = idx(*names.map { sf(it, 10) }.toTypedArray())
        val st = state(*names.map { entry(it, 10, "sha256:s") }.toTypedArray())
        // Only 1 of 4 files left: no removal is RECORDED, but the system still syncs (the missing ones come back).
        val tripped = RomSyncPlan.plan(input(listOf("psx"), server, listOf(lf("psx/G1.chd", 10)), st, hashes = mapOf("psx/G1.chd" to "sha256:s")))
        assertTrue(tripped.newlyRemoved.isEmpty())
        assertEquals(listOf("psx/G2.chd", "psx/G3.chd", "psx/G4.chd"), tripped.actions.filter { it.op == RomOp.GET }.map { it.path }.sorted())
        assertEquals(RomClass.MISSING, tripped.classOf("psx/G2.chd"))
        assertTrue(tripped.notes.single().contains("not recording removals"))
        // ...and pushes still happen for that system
        val withNew = RomSyncPlan.plan(input(listOf("psx"), server, listOf(lf("psx/G1.chd", 10), lf("psx/New.chd", 3)), st,
            run = RomRun.AUTO, hashes = mapOf("psx/G1.chd" to "sha256:s")))
        assertEquals(listOf("psx/New.chd"), withNew.actions.filter { it.op == RomOp.PUSH }.map { it.path })
        assertTrue(withNew.newlyRemoved.isEmpty())
        // An unreadable root records nothing either.
        val unreadable = RomSyncPlan.plan(input(listOf("psx"), server, emptyList(), st, roots = mapOf("psx" to RomRootStatus(false))))
        assertTrue(unreadable.newlyRemoved.isEmpty() && unreadable.actions.isEmpty())
        // 3 of 4 present: the missing one is a real removal.
        val local = names.take(3).map { lf(it, 10) }
        val ok = RomSyncPlan.plan(input(listOf("psx"), server, local, st, hashes = names.associateWith { "sha256:s" }))
        assertEquals(listOf("psx/G4.chd"), ok.newlyRemoved.map { it.path })
        assertEquals("detected", ok.newlyRemoved[0].how)
        assertEquals(RomClass.REMOVED_HERE, ok.classOf("psx/G4.chd"))
        assertEquals(0, ok.count(RomOp.GET))
    }

    @Test fun explicitGetClearsRemovedHere() {
        val removed = RomRemovedHere()
        removed.record(RomRemovedEntry("neogeo/mslug.neo", 12, null, "t", "detected"))
        val server = idx(sf("neogeo/mslug.neo", 12))
        val sync = RomSyncPlan.plan(input(listOf("neogeo"), server, removed = removed))
        assertEquals(0, sync.count(RomOp.GET))
        val unitId = server.units.single().id
        val get = RomSyncPlan.planGet(input(listOf("neogeo"), server, removed = removed), setOf(unitId))
        assertEquals(listOf("neogeo/mslug.neo"), get.actions.filter { it.op == RomOp.GET }.map { it.path })
        assertEquals(listOf("neogeo/mslug.neo"), get.clearsRemoved)
        assertTrue(get.actions.single().reason.contains("removed on this device before"))
        // off mode does not stop an explicit get
        val off = RomPlanInput(RomRun.SYNC, listOf("neogeo"), server, local = emptyList(), removedHere = removed,
            modes = mapOf("neogeo" to RomMode.OFF))
        assertEquals(1, RomSyncPlan.planGet(off, setOf(unitId)).count(RomOp.GET))
        assertEquals(0, RomSyncPlan.plan(off).actions.size)
        assertTrue(RomSyncPlan.plan(off).notes.single().contains("off for NEOGEO"))
    }

    @Test fun conflictNamesForSingleFiles() {
        assertEquals("snes/Zelda (USA) (from odin3).sfc", RomSyncPlan.conflictName("snes/Zelda (USA).sfc", "odin3", emptySet()))
        assertEquals("snes/Zelda (USA) (from odin3 2).sfc",
            RomSyncPlan.conflictName("snes/Zelda (USA).sfc", "odin3", setOf("snes/zelda (usa) (from odin3).sfc")))
        assertEquals("snes/Z (from odin3 3).sfc", RomSyncPlan.conflictName("snes/Z.sfc", "odin3",
            setOf("snes/z (from odin3).sfc", "snes/z (from odin3 2).sfc")))
        assertEquals("Odin 3.x", RomSyncPlan.sanitizeDevice("Odin 3.x/<>"))
        assertEquals(24, RomSyncPlan.sanitizeDevice("a".repeat(40)).length)
        // test23 review 6: a 24th character that is a space is trimmed again after the cut
        assertEquals("a".repeat(23), RomSyncPlan.sanitizeDevice("a".repeat(23) + " b"))
        // the (Disc N) tag stays put, so the renamed disc still groups
        val renamed = RomSyncPlan.conflictName("psx/Game (Disc 1).chd", "odin3", emptySet())
        assertEquals("psx/Game (Disc 1) (from odin3).chd", renamed)
        assertEquals("Game (from odin3)", RomUnits.discGameName(renamed.substringAfterLast('/')))
        // in a plan: the device copy is renamed (and pushed), the server copy is fetched, a taken name gets " 2"
        val server = idx(sf("psx/Game (Disc 1).chd", 10, "sha256:srv"))
        val local = listOf(lf("psx/Game (Disc 1).chd", 12), lf("psx/Game (Disc 1) (from odin3).chd", 5))
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, local, hashes = mapOf("psx/Game (Disc 1).chd" to "sha256:mine")))
        val c = plan.actions.single { it.op == RomOp.CONFLICT }
        assertEquals(listOf("psx/Game (Disc 1).chd" to "psx/Game (Disc 1) (from odin3 2).chd"), c.moves)
        assertTrue(plan.actions.any { it.op == RomOp.GET && it.path == "psx/Game (Disc 1).chd" })
        assertTrue(plan.actions.any { it.op == RomOp.PUSH && it.path == "psx/Game (Disc 1) (from odin3 2).chd" })
    }

    @Test fun conflictMovesACueBinSetIntoAFolder() {
        val sheets = mapOf("psx/Crash/Crash.cue" to "FILE \"Crash.bin\" BINARY\n  TRACK 01 MODE2/2352\n")
        val server = idx(sf("psx/Crash/Crash.cue", 50, "sha256:cue"), sf("psx/Crash/Crash.bin", 900, "sha256:srvbin"))
        val local = listOf(lf("psx/Crash/Crash.cue", 50), lf("psx/Crash/Crash.bin", 800))
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, local, sheets = sheets,
            hashes = mapOf("psx/Crash/Crash.cue" to "sha256:cue", "psx/Crash/Crash.bin" to "sha256:mine")))
        val c = plan.actions.single { it.op == RomOp.CONFLICT }
        assertEquals(setOf(
            "psx/Crash/Crash.bin" to "psx/Crash/Crash (from odin3)/Crash.bin",
            "psx/Crash/Crash.cue" to "psx/Crash/Crash (from odin3)/Crash.cue"), c.moves.toSet())
        assertEquals(setOf("psx/Crash/Crash.bin", "psx/Crash/Crash.cue"),
            plan.actions.filter { it.op == RomOp.GET }.map { it.path }.toSet())
        // the moved set is pushed bin first, sheet last (the order itself, not just the set)
        assertEquals(listOf("psx/Crash/Crash (from odin3)/Crash.bin", "psx/Crash/Crash (from odin3)/Crash.cue"),
            plan.actions.filter { it.op == RomOp.PUSH }.map { it.path })
        assertEquals(0, plan.count(RomOp.NEEDS_YOU))
    }

    @Test fun aConflictSetWhoseSheetSortsFirstStillPushesAndFetchesDataFirst() {
        // "Alpha.cue" sorts before "Zeta.bin": the order must come from the file kind, not the name (test5)
        val sheets = mapOf("psx/G/Alpha.cue" to "FILE \"Zeta.bin\" BINARY\n  TRACK 01 MODE2/2352\n")
        val server = idx(sf("psx/G/Alpha.cue", 50, "sha256:cue", unit = "u1"), sf("psx/G/Zeta.bin", 900, "sha256:srvbin", unit = "u1"))
        val local = listOf(lf("psx/G/Alpha.cue", 50), lf("psx/G/Zeta.bin", 800))
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, local, sheets = sheets,
            hashes = mapOf("psx/G/Alpha.cue" to "sha256:cue", "psx/G/Zeta.bin" to "sha256:mine")))
        assertEquals(1, plan.count(RomOp.CONFLICT))
        assertEquals(listOf("psx/G/Alpha (from odin3)/Zeta.bin", "psx/G/Alpha (from odin3)/Alpha.cue"),
            plan.actions.filter { it.op == RomOp.PUSH }.map { it.path })
        assertEquals(listOf("psx/G/Zeta.bin", "psx/G/Alpha.cue"),
            plan.actions.filter { it.op == RomOp.GET }.map { it.path })
    }

    @Test fun memberOutsideTheSheetFolderNeedsYou() {
        val server = idx(sf("psx/Crash/Crash.cue", 50, "sha256:srv"), sf("psx/Other/Crash.bin", 900, "sha256:b"))
        val local = listOf(lf("psx/Crash/Crash.cue", 51), lf("psx/Other/Crash.bin", 900))
        val unit = RomUnit("u1", "psx", "Crash", "cue", "psx/Crash/Crash.cue",
            listOf("psx/Crash/Crash.cue", "psx/Other/Crash.bin"), emptyList())
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, local, units = listOf(unit),
            hashes = mapOf("psx/Crash/Crash.cue" to "sha256:mine", "psx/Other/Crash.bin" to "sha256:b")))
        val n = plan.actions.single { it.op == RomOp.NEEDS_YOU }
        assertEquals("psx/Crash/Crash.cue", n.path)
        assertTrue(n.reason.contains("by hand"))
        assertEquals(0, plan.count(RomOp.CONFLICT))
        assertEquals(0, plan.count(RomOp.GET))
    }

    @Test fun firstPushAsksAndLocalOnlyNeverPushes() {
        val local = listOf(lf("gba/Mine.gba", 100), lf("gba/Tr.gba", 50))
        val first = RomSyncPlan.plan(input(listOf("gba"), idx(), local, answered = emptySet()))
        assertEquals(0, first.count(RomOp.PUSH))
        val ask = first.askFirstPush.single()
        assertEquals("gba", ask.system)
        assertEquals(150L, ask.bytes)
        assertEquals(setOf("gba/Mine.gba", "gba/Tr.gba"), ask.files.toSet())
        // Not now: nothing changes, asked again
        val answered = HashSet<String>()
        val lo = RomLocalOnly()
        assertFalse(RomSyncPlan.applyFirstPush(ask, RomSyncPlan.FirstPushAnswer.NOT_NOW, lo, answered))
        assertTrue(answered.isEmpty())
        // Keep on this device only: never pushed; a file added later pushes normally
        assertFalse(RomSyncPlan.applyFirstPush(ask, RomSyncPlan.FirstPushAnswer.KEEP_LOCAL, lo, answered))
        assertEquals(setOf("gba"), answered)
        val later = RomSyncPlan.plan(input(listOf("gba"), idx(), local + lf("gba/New.gba", 10), localOnly = lo, answered = answered))
        assertEquals(listOf("gba/New.gba"), later.actions.filter { it.op == RomOp.PUSH }.map { it.path })
        assertEquals(RomClass.LOCAL_ONLY, later.classOf("gba/Mine.gba"))
        assertTrue(later.askFirstPush.isEmpty())
        // Upload them: pushed
        assertTrue(RomSyncPlan.applyFirstPush(ask, RomSyncPlan.FirstPushAnswer.UPLOAD, RomLocalOnly(), HashSet()))
        // an automatic pass in on-demand mode pushes but does not download
        val auto = RomSyncPlan.plan(input(listOf("gba"), idx(sf("gba/Srv.gba", 5)), local, run = RomRun.AUTO))
        assertEquals(2, auto.count(RomOp.PUSH))
        assertEquals(0, auto.count(RomOp.GET))
    }

    @Test fun smallestUnitFirstAndSheetLastOnUpload() {
        val server = idx(sf("psx/Big (Disc 1).chd", 900), sf("psx/Big (Disc 2).chd", 900), sf("psx/Tiny.chd", 5), sf("psx/Mid.chd", 100))
        val down = RomSyncPlan.plan(input(listOf("psx"), server))
        assertEquals(listOf("psx/Tiny.chd", "psx/Mid.chd", "psx/Big (Disc 1).chd", "psx/Big (Disc 2).chd"),
            down.actions.filter { it.op == RomOp.GET }.map { it.path })
        val sheets = mapOf("psx/Big/Game.m3u" to "Game.cue\n", "psx/Big/Game.cue" to "FILE \"Game.bin\" BINARY\n")
        val local = listOf(lf("psx/Big/Game.m3u", 9), lf("psx/Big/Game.cue", 40), lf("psx/Big/Game.bin", 500), lf("psx/Small.chd", 10))
        val up = RomSyncPlan.plan(input(listOf("psx"), idx(), local, sheets = sheets))
        assertEquals(listOf("psx/Small.chd", "psx/Big/Game.bin", "psx/Big/Game.cue", "psx/Big/Game.m3u"),
            up.actions.filter { it.op == RomOp.PUSH }.map { it.path })
        // uploads come after downloads
        val both = RomSyncPlan.plan(input(listOf("psx"), idx(sf("psx/Srv.chd", 5)), local, sheets = sheets))
        assertEquals(RomOp.GET, both.actions.first().op)
        assertEquals(RomOp.PUSH, both.actions.last().op)
    }

    @Test fun spaceCheckStopsThePlan() {
        val mib = 1024L * 1024
        val server = idx(sf("psx/Small.chd", 10 * mib), sf("psx/Large.chd", 50 * mib))
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, free = 300 * mib))
        assertEquals(listOf("psx/Small.chd"), plan.actions.filter { it.op == RomOp.GET }.map { it.path })
        assertNotNull(plan.blocked)
        assertTrue(plan.blocked!!.startsWith("Not enough space for Large.chd (needs 306.0 MiB, 290.0 MiB free)"))
        assertEquals(listOf("psx/Large.chd"), plan.deferredDownloads.map { it.path })
        assertEquals(10 * mib, plan.neededBytes)
        val roomy = RomSyncPlan.plan(input(listOf("psx"), server, free = 1000 * mib))
        assertEquals(null, roomy.blocked)
        assertEquals(2, roomy.count(RomOp.GET))
        assertTrue(roomy.toText().contains("2 to download"))
    }

    // ---------------------------------------------------------------- FIX-KOTLIN D, G, H

    @Test fun firstPushAnswerComesOnlyFromThePrefsNotFromAnEarlierUpload() {
        val st = state(entry("gba/Conflict (from odin3).gba", 5, "sha256:c", origin = "uploaded"))
        val local = listOf(lf("gba/Conflict (from odin3).gba", 5), lf("gba/New.gba", 9))
        val plan = RomSyncPlan.plan(input(listOf("gba"), idx(sf("gba/Conflict (from odin3).gba", 5, "sha256:c")), local, st,
            answered = emptySet(), hashes = mapOf("gba/Conflict (from odin3).gba" to "sha256:c")))
        assertEquals(0, plan.count(RomOp.PUSH))
        assertEquals(listOf("gba/New.gba"), plan.askFirstPush.single().files)
        // answered in the prefs (any case): pushes
        val ok = RomSyncPlan.plan(input(listOf("gba"), idx(), listOf(lf("gba/New.gba", 9)), answered = setOf("GBA")))
        assertEquals(1, ok.count(RomOp.PUSH))
    }

    @Test fun aDeviceReincludeRuleBeatsTheServersIgnoredField() {
        // the server ignores *.sav and says so in the listing's `ignored` field; the device re-includes one file
        val srvRules = "*.sav\n"
        val server = RomIndexData(true, srvRules, listOf(
            RomServerFile("gba/Keep.sav", 3, "sha256:k", null, 0L, null, "server:1 *.sav"),
            RomServerFile("gba/Other.sav", 3, "sha256:o", null, 0L, null, "server:1 *.sav")), emptyList())
        val ign = IgnoreRules.layered(srvRules, "!/gba/Keep.sav\n")
        val plan = RomSyncPlan.plan(input(listOf("gba"), server, ignore = ign))
        assertEquals(RomClass.MISSING, plan.classOf("gba/Keep.sav"))
        assertEquals(RomClass.IGNORED, plan.classOf("gba/Other.sav"))
        // a listing with no rule text: its `ignored` field still counts
        val bare = RomIndexData(true, "", listOf(RomServerFile("gba/X.sav", 3, "sha256:x", null, 0L, null, "server:1 *.sav")), emptyList())
        val p2 = RomSyncPlan.plan(input(listOf("gba"), bare, ignore = IgnoreRules.layered("", "")))
        assertEquals(RomClass.IGNORED, p2.classOf("gba/X.sav"))
    }

    @Test fun serverPathsThatAreNotPlainRelativePathsAreDropped() {
        for (bad in listOf("gba/../x.gba", "gba//x.gba", "gba/./x.gba", "/gba/x.gba", "gba/x\\..\\y.gba", "gba/x.gba/", "", "c:/x"))
            assertFalse(bad, RomSyncPlan.safePath(bad))
        assertTrue(RomSyncPlan.safePath("gba/Sub Dir/Game (USA) [!].gba"))
        val server = idx(sf("gba/../../etc/x.gba", 5), sf("gba/ok.gba", 5))
        val plan = RomSyncPlan.plan(input(listOf("gba"), server))
        assertEquals(listOf("gba/ok.gba"), plan.actions.filter { it.op == RomOp.GET }.map { it.path })
        assertTrue(plan.notes.any { it.contains("not a plain relative path") })
    }

    @Test fun aFileSyncedAfterTheListingWasFetchedIsNeverGoneFromServer() {
        val st = RomSyncIndex("https://pc")
        st.put(RomIndexEntry("gba/Pushed.gba", null, 5, 1L, "sha256:p", "sha256:p", "uploaded", "2026-12-19T11:30:00Z"))
        st.put(RomIndexEntry("gba/Old.gba", null, 5, 1L, "sha256:o", "sha256:o", "downloaded", "2026-12-01T00:00:00Z"))
        val local = listOf(lf("gba/Pushed.gba", 5), lf("gba/Old.gba", 5))
        val inp = RomPlanInput(run = RomRun.SYNC, systems = listOf("gba"), index = idx(sf("gba/x.gba", 1)), local = local, state = st,
            pushAnswered = setOf("gba"), listingFetched = "2026-12-19T11:00:00Z")
        val plan = RomSyncPlan.plan(inp)
        assertEquals(RomClass.DEFERRED, plan.classOf("gba/Pushed.gba"))
        assertEquals(listOf("gba/Old.gba"), plan.goneFromServer)
    }

    @Test fun aBigFilePatchedHereIsAConflictNotAnUpdateWhenTheServerCopyChanges() {
        val big = 1_288_490_188L
        val server = idx(sf("psx/Big.iso", big, "samp1:new"), sf("psx/Same.iso", big, "samp1:new"))
        val local = listOf(lf("psx/Big.iso", big, mtime = 9L), lf("psx/Same.iso", big, mtime = 5L))
        val st = state(
            RomIndexEntry("psx/Big.iso", null, big, 5L, "samp1:old", "samp1:old", "downloaded", null),
            RomIndexEntry("psx/Same.iso", null, big, 5L, "samp1:old", "samp1:old", "downloaded", null))
        val plan = RomSyncPlan.plan(input(listOf("psx"), server, local, st,
            hashes = mapOf("psx/Big.iso" to "samp1:old", "psx/Same.iso" to "samp1:old")))
        // a sampled hash cannot prove the patched copy is untouched: keep both, never replace it
        assertEquals(RomClass.CONFLICT, plan.classOf("psx/Big.iso"))
        // size and mtime as recorded: an ordinary server update
        assertEquals(RomClass.UPDATED_ON_SERVER, plan.classOf("psx/Same.iso"))
    }

    // ---------------------------------------------------------------- turnkey F1: other folder names, T5: on demand

    private fun RomPlan.transfers() = actions.filter { it.op != RomOp.SKIP && it.op != RomOp.NEEDS_YOU }.map { it.op to it.path }
    private fun RomPlan.paths(op: RomOp) = actions.filter { it.op == op }.map { it.path }.sorted()
    private fun same(vararg paths: String) = paths.associateWith { "sha256:s" }
    private fun auto(vararg dirs: String) = dirs.associateWith { RomMode.AUTO }

    private fun plan(
        systems: List<String>, server: RomIndexData, local: List<RomLocalFile> = emptyList(),
        siblings: List<RomLocalFile> = emptyList(), state: RomSyncIndex = RomSyncIndex("https://pc"),
        run: RomRun = RomRun.SYNC, modes: Map<String, RomMode> = emptyMap(), hashes: Map<String, String> = emptyMap(),
        removed: RomRemovedHere = RomRemovedHere(), localOnly: RomLocalOnly = RomLocalOnly(),
        answered: Set<String> = systems.toSet(), listingOk: Boolean = true, sheets: Map<String, String> = emptyMap(),
        deviceDirs: Map<String, String> = emptyMap(),
    ) = RomPlanInput(
        run = run, systems = systems, index = server, listingOk = listingOk, local = local, localSheets = sheets,
        state = state, removedHere = removed, localOnly = localOnly, pushAnswered = answered, modes = modes,
        device = "odin3", localHash = { hashes[it.path] }, siblings = siblings, deviceDirs = deviceDirs,
    )

    @Test fun oneWonderSwanFolderServesBothServerFoldersWithoutATransfer() {
        val server = idx(sf("wonderswan/Mono.ws", 10), sf("wonderswancolor/Color.wsc", 20))
        // the device's ws folder, bound to wonderswan, holds both kinds; wonderswancolor's own folder is empty
        val binding = RomFolderBinding.bind(listOf("wonderswan", "wonderswancolor"), true, emptyMap(), listOf("t"), { listOf("ws") })
        assertEquals("ws", binding.folders.getValue("wonderswan").prefix)
        val local = listOf(lf("wonderswan/Mono.ws", 10), lf("wonderswan/Color.wsc", 20))
        val systems = listOf("wonderswan", "wonderswancolor")
        val p = RomSyncPlan.plan(plan(systems, server, local, modes = auto("wonderswan", "wonderswancolor"),
            answered = emptySet(), hashes = same("wonderswan/Mono.ws", "wonderswan/Color.wsc")))
        assertTrue(p.transfers().toString(), p.transfers().isEmpty())
        assertTrue(p.askFirstPush.isEmpty() && p.newlyRemoved.isEmpty() && p.goneFromServer.isEmpty())
        assertEquals(RomClass.ELSEWHERE, p.classOf("wonderswan/Color.wsc"))
        assertEquals(RomClass.ELSEWHERE, p.classOf("wonderswancolor/Color.wsc"))
        assertEquals(RomClass.SAME, p.classOf("wonderswan/Mono.ws"))
        assertTrue(p.paths(RomOp.NEEDS_YOU).isEmpty())
    }

    @Test fun aRenamedServerFolderCostsNoTransfer() {
        val server = idx(sf("genesis/Sonic.md", 10), sf("genesis/Gone.md", 11), sf("genesis/Kept.md", 12))
        val local = listOf(lf("genesis/Sonic.md", 10), lf("genesis/Mine.md", 9))
        val removed = RomRemovedHere().also { it.record(RomRemovedEntry("md/Gone.md", 11, null, "t", "app")) }
        val only = RomLocalOnly().also { it.add("md/Mine.md"); it.add("md/Kept.md") }
        val st = state(entry("md/Sonic.md", 10, "sha256:s"), entry("md/Gone.md", 11, "sha256:s"))
        val p = RomSyncPlan.plan(plan(listOf("genesis"), server, local, state = st, removed = removed, localOnly = only,
            modes = auto("genesis"), hashes = same("genesis/Sonic.md")))
        assertEquals(listOf(RomOp.GET to "genesis/Kept.md"), p.transfers())
        assertEquals(listOf("genesis/Sonic.md"), p.newBases.map { it.path })
        assertEquals(RomClass.REMOVED_HERE, p.classOf("genesis/Gone.md"))
        assertEquals(RomClass.LOCAL_ONLY, p.classOf("genesis/Mine.md"))
        assertTrue(p.newlyRemoved.isEmpty() && p.clearsRemoved.isEmpty())
        // with a listing that cannot say the old folder is gone, the carried removal waits instead
        val partial = RomSyncPlan.plan(plan(listOf("genesis"), idx(sf("genesis/Gone.md", 11), complete = false), removed = removed,
            modes = auto("genesis")))
        assertEquals(RomClass.DEFERRED, partial.classOf("genesis/Gone.md"))
        assertEquals(0, partial.count(RomOp.GET))
        // an explicit get fetches it and forgets the old entry
        val id = server.units.single { it.primary == "genesis/Gone.md" }.id
        val get = RomSyncPlan.planGet(plan(listOf("genesis"), server, removed = removed), setOf(id))
        assertEquals(listOf("genesis/Gone.md"), get.paths(RomOp.GET))
        assertEquals(listOf("md/Gone.md"), get.clearsRemoved)
    }

    @Test fun removalsOfAFolderTheServerStillHasDoNotCarryOver() {
        val server = idx(sf("md/Other.md", 1), sf("genesis/Gone.md", 11))
        val removed = RomRemovedHere().also { it.record(RomRemovedEntry("md/Gone.md", 11, null, "t", "app")) }
        val p = RomSyncPlan.plan(plan(listOf("genesis"), server, removed = removed, modes = auto("genesis")))
        assertEquals(listOf("genesis/Gone.md"), p.paths(RomOp.GET))
    }

    @Test fun elsewhereComesBeforeRemovedHere() {
        val server = idx(sf("genesis/Sonic.md", 10))
        val removed = RomRemovedHere().also { it.record(RomRemovedEntry("genesis/Sonic.md", 10, null, "t", "app")) }
        val st = state(entry("genesis/Sonic.md", 10, "sha256:s"))
        for (input in listOf(
            plan(listOf("genesis"), server, siblings = listOf(lf("md/Sonic.md", 10)), removed = removed, hashes = same("md/Sonic.md")),
            plan(listOf("genesis"), server, siblings = listOf(lf("md/Sonic.md", 10)), state = st, hashes = same("md/Sonic.md")))) {
            val p = RomSyncPlan.plan(input)
            assertEquals(RomClass.ELSEWHERE, p.classOf("genesis/Sonic.md"))
            assertTrue(p.newlyRemoved.isEmpty() && p.transfers().isEmpty())
        }
    }

    @Test fun aDifferentFileUnderAnotherNameNeedsThePlayer() {
        val server = idx(sf("md/Sonic.md", 10), sf("md/Big.md", 30, null), sf("genesis/Tails.md", 10))
        val siblings = listOf(lf("genesis/Sonic.md", 12), lf("genesis/Big.md", 30))
        val local = listOf(lf("megadrive/Tails.md", 14))
        val p = RomSyncPlan.plan(plan(listOf("md", "megadrive"), server, local, siblings, modes = auto("md", "megadrive")))
        assertTrue(p.transfers().toString(), p.transfers().isEmpty())
        // the server side: a different size, and a listing without a hash, both count as different
        assertEquals(listOf("md/Big.md", "md/Sonic.md", "megadrive/Tails.md"), p.paths(RomOp.NEEDS_YOU))
        assertEquals("another copy is in genesis", p.actions.first { it.path == "md/Sonic.md" }.reason)
        assertEquals(RomClass.CONFLICT, p.classOf("md/Sonic.md"))
        // an unreadable hash counts as different
        val unread = RomSyncPlan.plan(plan(listOf("md"), idx(sf("md/Sonic.md", 10)), siblings = listOf(lf("genesis/Sonic.md", 10))))
        assertEquals(listOf("md/Sonic.md"), unread.paths(RomOp.NEEDS_YOU))
        assertEquals(0, unread.count(RomOp.GET))
    }

    @Test fun otherShelvesAndOtherSubFoldersAreNotTheSameFile() {
        val server = idx(sf("psx/Game.chd", 10), sf("saturn/B/Track 02.bin", 10))
        val siblings = listOf(lf("saturn/Game.chd", 10), lf("saturnjp/A/Track 02.bin", 10))
        val p = RomSyncPlan.plan(plan(listOf("psx", "saturn"), server, siblings = siblings,
            hashes = same("saturn/Game.chd", "saturnjp/A/Track 02.bin")))
        assertEquals(listOf("psx/Game.chd", "saturn/B/Track 02.bin"), p.paths(RomOp.GET))
    }

    @Test fun aSubFolderThatBecameTheMainFolderIsNotSentOrFetchedAgain() {
        // own folder: genesis/ was a sub-folder, the server's md folder is gone and genesis now uses the folder itself
        val server = idx(sf("genesis/Sonic.md", 10), sf("genesis/Disc/Track 01.bin", 9))
        val local = listOf(lf("genesis/genesis/Sonic.md", 10), lf("genesis/genesis/Disc/Track 01.bin", 9))
        val p = RomSyncPlan.plan(plan(listOf("genesis"), server, local, modes = auto("genesis"),
            hashes = same("genesis/genesis/Sonic.md", "genesis/genesis/Disc/Track 01.bin")))
        assertTrue(p.transfers().toString(), p.transfers().isEmpty())
        assertTrue(p.paths(RomOp.NEEDS_YOU).isEmpty())
    }

    @Test fun aGameOfSeveralFilesIsNeverLeftHalf() {
        val sheets = mapOf("saturn/A/A.cue" to "FILE \"t1.bin\" BINARY\nFILE \"t2.bin\" BINARY\n")
        val server = RomIndexData(true, "", listOf(sf("saturn/A/A.cue", 5), sf("saturn/A/t1.bin", 10), sf("saturn/A/t2.bin", 20)),
            listOf(RomUnit("u", "saturn", "A", "cue", "saturn/A/A.cue", listOf("saturn/A/A.cue", "saturn/A/t1.bin", "saturn/A/t2.bin"), emptyList())))
        val all = listOf(lf("saturnjp/A/A.cue", 5), lf("saturnjp/A/t1.bin", 10), lf("saturnjp/A/t2.bin", 20))
        fun run(local: List<RomLocalFile>, siblings: List<RomLocalFile>) = RomSyncPlan.plan(plan(listOf("saturn"), server, local,
            siblings, sheets = sheets, hashes = (local + siblings).associate { it.path to "sha256:s" }))
        // all of it elsewhere: nothing comes
        assertEquals(0, run(emptyList(), all).count(RomOp.GET))
        // only one track elsewhere: all of it comes
        assertEquals(3, run(emptyList(), all.subList(1, 2)).count(RomOp.GET))
        // part of it here: the rest comes, whatever the sibling has
        assertEquals(listOf("saturn/A/t2.bin"), run(listOf(lf("saturn/A/A.cue", 5), lf("saturn/A/t1.bin", 10)), all).paths(RomOp.GET))
        // one different file elsewhere: nothing of the game is fetched
        val other = run(emptyList(), listOf(lf("saturnjp/A/A.cue", 6), lf("saturnjp/A/t1.bin", 10)))
        assertEquals(0, other.count(RomOp.GET))
        assertEquals(listOf("saturn/A/A.cue", "saturn/A/t2.bin"), other.paths(RomOp.NEEDS_YOU))
    }

    @Test fun theSameGameInTwoServerFoldersComesOnce() {
        val server = idx(sf("md/Sonic.md", 10), sf("genesis/Sonic.md", 10))
        val both = plan(listOf("genesis", "md"), server, run = RomRun.AUTO, modes = auto("md", "genesis"))
        assertEquals(listOf("md/Sonic.md"), RomSyncPlan.plan(both).paths(RomOp.GET))
        // only the later folder is auto-sync: it still gets the game
        val later = plan(listOf("genesis", "md"), server, run = RomRun.AUTO, modes = auto("genesis"))
        assertEquals(listOf("genesis/Sonic.md"), RomSyncPlan.plan(later).paths(RomOp.GET))
        // removed from the earlier folder: it does not come back through the later one
        val removed = RomRemovedHere().also { it.record(RomRemovedEntry("md/Sonic.md", 10, null, "t", "app")) }
        val gone = plan(listOf("genesis", "md"), server, run = RomRun.AUTO, modes = auto("md", "genesis"), removed = removed)
        assertEquals(0, RomSyncPlan.plan(gone).count(RomOp.GET))
        // an explicit get still fetches what was asked for
        val id = server.units.single { it.primary == "genesis/Sonic.md" }.id
        assertEquals(listOf("genesis/Sonic.md"), RomSyncPlan.planGet(both, setOf(id)).paths(RomOp.GET))
    }

    @Test fun theSameNewFileInTwoDeviceFoldersGoesUpOnce() {
        val local = listOf(lf("md/Mine.md", 10), lf("genesis/Mine.md", 10))
        val p = RomSyncPlan.plan(plan(listOf("genesis", "md"), idx(), local, run = RomRun.AUTO,
            hashes = same("md/Mine.md", "genesis/Mine.md")))
        assertEquals(listOf("md/Mine.md"), p.paths(RomOp.PUSH))
    }

    @Test fun explicitGetSaysWhereTheGameAlreadyIs() {
        val server = idx(sf("wonderswancolor/Color.wsc", 20))
        val p = RomSyncPlan.planGet(plan(listOf("wonderswancolor"), server, siblings = listOf(lf("wonderswan/Color.wsc", 20)),
            hashes = same("wonderswan/Color.wsc"), deviceDirs = mapOf("wonderswan" to "ws")), setOf(server.units.single().id))
        assertEquals(0, p.count(RomOp.GET))
        assertEquals(listOf("Already here as ws/Color.wsc"), p.notes)
        val other = RomSyncPlan.planGet(plan(listOf("wonderswancolor"), server, siblings = listOf(lf("wonderswan/Color.wsc", 21)),
            deviceDirs = mapOf("wonderswan" to "ws")), setOf(server.units.single().id))
        assertEquals(0, other.count(RomOp.GET))
        assertEquals(listOf("Not fetched, another copy is in ws: Color.wsc"), other.notes)
    }

    @Test fun onDemandUpdatesWhatIsHereAndNothingElse() {
        val server = idx(sf("nes/Updated.nes", 10, "sha256:new"), sf("nes/Missing.nes", 5), sf("nes/Both.nes", 7, "sha256:new"),
            sf("nes/Patched.nes", 8, "sha256:old"))
        val local = listOf(lf("nes/Updated.nes", 9), lf("nes/Both.nes", 6), lf("nes/Patched.nes", 9))
        val st = state(entry("nes/Updated.nes", 9, "sha256:old"), entry("nes/Both.nes", 6, "sha256:old"),
            entry("nes/Patched.nes", 9, "sha256:old"))
        val hashes = mapOf("nes/Updated.nes" to "sha256:old", "nes/Both.nes" to "sha256:mine", "nes/Patched.nes" to "sha256:mine")
        val p = RomSyncPlan.plan(plan(listOf("nes"), server, local, state = st, run = RomRun.AUTO, hashes = hashes))
        assertEquals(listOf(RomOp.UPDATE to "nes/Updated.nes"), p.transfers())
        assertTrue(p.actions.all { it.moves.isEmpty() })
        val off = RomSyncPlan.plan(plan(listOf("nes"), server, local, state = st, run = RomRun.AUTO, hashes = hashes,
            modes = mapOf("nes" to RomMode.OFF)))
        assertTrue(off.actions.isEmpty())
    }

    @Test fun onDemandNeverLeavesAGameHalfUpdated() {
        fun disc(vararg files: RomServerFile) = RomIndexData(true, "", files.toList(), listOf(
            RomUnit("u", "psx", "A", "cue", "psx/A.cue", files.map { it.path }, emptyList())))
        val st = state(entry("psx/A.cue", 5, "sha256:old"), entry("psx/a1.bin", 10, "sha256:old"))
        val local = listOf(lf("psx/A.cue", 5), lf("psx/a1.bin", 10))
        fun run(server: RomIndexData, mine: String) = RomSyncPlan.plan(plan(listOf("psx"), server, local, state = st,
            run = RomRun.AUTO, hashes = mapOf("psx/A.cue" to "sha256:old", "psx/a1.bin" to mine)))
        // the new sheet names a file that is not here: the old game stays
        val added = disc(sf("psx/A.cue", 6, "sha256:new"), sf("psx/a1.bin", 10, "sha256:old"), sf("psx/a2.bin", 10, "sha256:new"))
        assertTrue(run(added, "sha256:old").transfers().isEmpty())
        // a file of the game was changed here: nothing of it is replaced
        val patched = disc(sf("psx/A.cue", 6, "sha256:new"), sf("psx/a1.bin", 10, "sha256:old"))
        assertTrue(run(patched, "sha256:mine").transfers().isEmpty())
        assertEquals(listOf("psx/A.cue"), run(patched, "sha256:old").paths(RomOp.UPDATE))
    }

    // ---------------------------------------------------------------- turnkey WP3 review

    @Test fun aFileTheServerDeletedDoesNotGoUpAgainAfterARename() {
        val st = state(entry("md/Old.md", 10, "sha256:s"))
        val local = listOf(lf("genesis/Old.md", 10), lf("genesis/New.md", 9))
        val p = RomSyncPlan.plan(plan(listOf("genesis"), idx(sf("genesis/Other.md", 1)), local, state = st, run = RomRun.AUTO))
        assertEquals(RomClass.GONE_FROM_SERVER, p.classOf("genesis/Old.md"))
        assertEquals(listOf("genesis/New.md"), p.paths(RomOp.PUSH))
        // the drive behind genesis is unplugged: the device's md folder is bound to its own name again
        val back = RomSyncPlan.plan(plan(listOf("md"), idx(), listOf(lf("md/Sonic.md", 10)), run = RomRun.AUTO,
            state = state(entry("genesis/Sonic.md", 10, "sha256:s"))))
        assertTrue(back.transfers().toString(), back.transfers().isEmpty())
        // a sub-folder that became the main one: neither its deleted nor its local-only files go up
        val nested = RomSyncPlan.plan(plan(listOf("genesis"), idx(sf("genesis/Other.md", 1)),
            listOf(lf("genesis/genesis/Old.md", 10), lf("genesis/genesis/Mine.md", 9)), run = RomRun.AUTO,
            state = state(entry("genesis/Old.md", 10, "sha256:s")), localOnly = RomLocalOnly().also { it.add("genesis/Mine.md") }))
        assertTrue(nested.transfers().toString(), nested.transfers().isEmpty())
    }

    @Test fun aFolderWithOnlyIgnoredFilesCountsAsGone() {
        val left = RomServerFile("md/Thumbs.db", 1, null, null, 0L, null, "built-in:2 Thumbs.db")
        val removed = RomRemovedHere().also { it.record(RomRemovedEntry("md/Gone.md", 11, null, "t", "app")) }
        val p = RomSyncPlan.plan(plan(listOf("genesis"), idx(left, sf("genesis/Gone.md", 11)), removed = removed, modes = auto("genesis")))
        assertEquals(RomClass.REMOVED_HERE, p.classOf("genesis/Gone.md"))
        assertEquals(0, p.count(RomOp.GET))
    }

    @Test fun aListWithoutHashesYetWaitsInsteadOfAsking() {
        val server = idx(sf("genesis/Sonic.md", 10, null), complete = false)
        val p = RomSyncPlan.plan(plan(listOf("genesis"), server, siblings = listOf(lf("md/Sonic.md", 10)), modes = auto("genesis"),
            hashes = same("md/Sonic.md")))
        assertEquals(RomClass.DEFERRED, p.classOf("genesis/Sonic.md"))
        assertTrue(p.paths(RomOp.NEEDS_YOU).isEmpty() && p.transfers().isEmpty())
    }

    @Test fun twoDifferentGamesOfOneNameInTwoServerFoldersBothSync() {
        val server = idx(sf("nes/Dr. Mario.nes", 10), sf("famicom/Dr. Mario.nes", 12, "sha256:jp"))
        val here = listOf(lf("nes/Dr. Mario.nes", 10))
        val systems = listOf("nes", "famicom")
        val p = RomSyncPlan.plan(plan(systems, server, here, modes = auto("nes", "famicom"), hashes = same("nes/Dr. Mario.nes")))
        assertEquals(listOf(RomOp.GET to "famicom/Dr. Mario.nes"), p.transfers())
        assertTrue(p.paths(RomOp.NEEDS_YOU).isEmpty())
        // and the other way: the new, different file goes up under its own folder
        val up = RomSyncPlan.plan(plan(systems, idx(sf("nes/Dr. Mario.nes", 10)), here + lf("famicom/Dr. Mario.nes", 12),
            modes = auto("nes", "famicom"), hashes = same("nes/Dr. Mario.nes")))
        assertEquals(listOf(RomOp.PUSH to "famicom/Dr. Mario.nes"), up.transfers())
        // the copy here cannot be read: nobody knows, so nothing moves
        val unread = RomSyncPlan.plan(plan(systems, idx(sf("nes/A.nes", 10), sf("famicom/A.nes", 10)), listOf(lf("nes/A.nes", 10)),
            modes = auto("nes", "famicom")))
        assertEquals(listOf("famicom/A.nes"), unread.paths(RomOp.NEEDS_YOU))
    }

    @Test fun aRealSubFolderNamedLikeTheShelfHoldsItsOwnGames() {
        // existing install: the server has nes/Famicom/ inside nes/
        val server = idx(sf("nes/Tetris.nes", 10), sf("nes/Famicom/Tetris.nes", 12, "sha256:jp"), sf("nes/Famicom/Same.nes", 9),
            sf("nes/Same.nes", 9))
        val local = listOf(lf("nes/Tetris.nes", 10), lf("nes/Same.nes", 9))
        val st = state(entry("nes/Tetris.nes", 10, "sha256:s"), entry("nes/Same.nes", 9, "sha256:s"))
        val p = RomSyncPlan.plan(plan(listOf("nes"), server, local, state = st, modes = auto("nes"),
            hashes = same("nes/Tetris.nes", "nes/Same.nes")))
        assertEquals(listOf("nes/Famicom/Same.nes", "nes/Famicom/Tetris.nes"), p.paths(RomOp.GET))
        assertTrue(p.paths(RomOp.NEEDS_YOU).isEmpty())
    }

    @Test fun isoTracksOfTwoGamesAreNotTheSameFile() {
        fun unit(d: String, t: String) = RomUnit("$d/$t", d, t, "cue", "$d/$t/$t.cue", listOf("$d/$t/$t.cue", "$d/$t/Track 02.iso"), emptyList())
        val server = RomIndexData(true, "", listOf(sf("pcenginecd/B/B.cue", 5), sf("pcenginecd/B/Track 02.iso", 20)), listOf(unit("pcenginecd", "B")))
        val p = RomSyncPlan.plan(plan(listOf("pcenginecd"), server, siblings = listOf(lf("tgcd/A/A.cue", 5), lf("tgcd/A/Track 02.iso", 30))))
        assertEquals(2, p.count(RomOp.GET))
    }

    @Test fun onDemandKeepsTheOldTracksWhenTheSheetHasANewName() {
        val server = RomIndexData(true, "", listOf(sf("psx/A v2.cue", 6, "sha256:new"), sf("psx/a1.bin", 11, "sha256:new")), listOf(
            RomUnit("u", "psx", "A", "cue", "psx/A v2.cue", listOf("psx/A v2.cue", "psx/a1.bin"), emptyList())))
        val st = state(entry("psx/A.cue", 5, "sha256:old"), entry("psx/a1.bin", 10, "sha256:old"))
        val p = RomSyncPlan.plan(plan(listOf("psx"), server, listOf(lf("psx/A.cue", 5), lf("psx/a1.bin", 10)), state = st, run = RomRun.AUTO,
            hashes = mapOf("psx/A.cue" to "sha256:old", "psx/a1.bin" to "sha256:old")))
        assertTrue(p.transfers().toString(), p.transfers().isEmpty())
    }

    /** The owner's server on a device set to auto-sync: his own folder names, nothing moves in either direction. */
    @Test fun theOwnersServerCostsNothing() {
        val dirs = listOf("genesis", "ngpc", "wonderswan", "wonderswancolor")
        val names = listOf("genesis/Sonic.md", "ngpc/Sonic Pocket.ngc", "wonderswan/Mono.ws", "wonderswancolor/Color.wsc")
        for (device in listOf(dirs, listOf("md", "ngp", "ws"))) {
            val b = RomFolderBinding.bind(dirs, true, emptyMap(), listOf("t"), { device })
            assertEquals(dirs.toSet(), b.folders.values.filter { it.shelf in setOf("md", "ngp", "ws") }.map { it.dir }.toSet())
            val files = names.map { n ->
                val f = b.folders.getValue(n.substringBefore('/'))
                // on slot's own names both WonderSwan kinds share ws, which is wonderswan's folder
                if (f.prefix in device) n else "wonderswan/" + n.substringAfter('/')
            }
            val p = RomSyncPlan.plan(plan(dirs, idx(*names.map { sf(it, 10) }.toTypedArray()), files.map { lf(it, 10) }, run = RomRun.AUTO,
                modes = auto(*dirs.toTypedArray()), hashes = same(*files.toTypedArray())))
            assertTrue(p.transfers().toString(), p.transfers().isEmpty())
            assertTrue(p.askFirstPush.isEmpty() && p.newlyRemoved.isEmpty() && p.paths(RomOp.NEEDS_YOU).isEmpty())
        }
    }
}
