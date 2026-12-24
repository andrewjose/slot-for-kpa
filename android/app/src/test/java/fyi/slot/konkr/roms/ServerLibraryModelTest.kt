package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLibraryModelTest {
    private fun sf(path: String, size: Long, hash: String? = "sha256:s", unit: String? = null, ignored: String? = null) =
        RomServerFile(path, size, hash, "\"e\"", 0L, unit, ignored)

    private fun unit(id: String, system: String, title: String, files: List<String>, kind: String = "single", missing: List<String> = emptyList()) =
        RomUnit(id, system, title, kind, files.first(), files, missing)

    private fun lf(path: String, size: Long) = RomLocalFile(path, size, 1L)

    private fun entry(path: String, size: Long, base: String?) = RomIndexEntry(path, null, size, 0L, null, base, "downloaded", null)

    private val GIB = 1024L * 1024 * 1024
    private val MIB = 1024L * 1024

    private fun input(
        index: RomIndexData, local: List<RomLocalFile>, state: RomSyncIndex = RomSyncIndex("https://pc"),
        removed: RomRemovedHere = RomRemovedHere(), hashes: Map<String, String> = emptyMap(), free: Long = -1L,
        systems: List<String> = listOf("psx", "nes"),
    ) = RomPlanInput(
        run = RomRun.SYNC, systems = systems, index = index, local = local, state = state, removedHere = removed,
        pushAnswered = setOf("psx", "nes"), ignore = IgnoreRules.layered("*.sav\n", ""), device = "odin3",
        freeBytes = free, localHash = { hashes[it.path] }, confirmConflicts = true,
    )

    /** A library with one unit in every marker state. */
    private fun fixture(): Pair<RomIndexData, RomPlan> {
        val files = listOf(
            sf("psx/Same (USA).chd", 100), sf("psx/Two (USA) (Disc 1).chd", 100), sf("psx/Two (USA) (Disc 2).chd", 100),
            sf("psx/Upd (USA).chd", 100, "sha256:new"), sf("psx/Conf (USA).chd", 100, "sha256:srv"),
            sf("psx/Gone (USA).chd", 100), sf("psx/Hid (USA).sav", 5), sf("psx/Fresh (USA).chd", 100),
            sf("psx/Incomplete (USA).cue", 10))
        val units = listOf(
            unit("u1", "psx", "Same (USA)", listOf("psx/Same (USA).chd")),
            unit("u2", "psx", "Two (USA)", listOf("psx/Two (USA) (Disc 1).chd", "psx/Two (USA) (Disc 2).chd"), "discs"),
            unit("u3", "psx", "Upd (USA)", listOf("psx/Upd (USA).chd")),
            unit("u4", "psx", "Conf (USA)", listOf("psx/Conf (USA).chd")),
            unit("u5", "psx", "Gone (USA)", listOf("psx/Gone (USA).chd")),
            unit("u6", "psx", "Hid (USA)", listOf("psx/Hid (USA).sav")),
            unit("u7", "psx", "Fresh (USA)", listOf("psx/Fresh (USA).chd")),
            unit("u8", "psx", "Incomplete (USA)", listOf("psx/Incomplete (USA).cue"), "cue", listOf("psx/Incomplete (USA).bin")))
        val index = RomIndexData(true, "", files, units)
        val local = listOf(
            lf("psx/Same (USA).chd", 100), lf("psx/Two (USA) (Disc 1).chd", 100),
            lf("psx/Upd (USA).chd", 100), lf("psx/Conf (USA).chd", 100))
        val st = RomSyncIndex("https://pc")
        st.put(entry("psx/Upd (USA).chd", 100, "sha256:old"))
        val removed = RomRemovedHere()
        removed.record(RomRemovedEntry("psx/Gone (USA).chd", 100, null, "t", "app"))
        val hashes = mapOf(
            "psx/Same (USA).chd" to "sha256:s", "psx/Two (USA) (Disc 1).chd" to "sha256:s",
            "psx/Upd (USA).chd" to "sha256:old", "psx/Conf (USA).chd" to "sha256:mine")
        return index to RomSyncPlan.plan(input(index, local, st, removed, hashes))
    }

    private fun markers(): Map<String, LibRow> {
        val (index, plan) = fixture()
        return ServerLibraryModel.rows(index, plan).associateBy { it.id }
    }

    @Test fun markersPerUnitState() {
        val m = markers()
        assertEquals(RomMarker.ON_DEVICE, m["u1"]!!.marker)
        assertEquals(RomMarker.PARTIAL, m["u2"]!!.marker)
        assertEquals(RomMarker.UPDATE, m["u3"]!!.marker)
        assertEquals(RomMarker.CONFLICT, m["u4"]!!.marker)
        assertEquals(RomMarker.REMOVED_HERE, m["u5"]!!.marker)
        assertEquals(RomMarker.HIDDEN, m["u6"]!!.marker)
        assertTrue(m["u6"]!!.detail!!.startsWith("ignored by"))
        assertEquals(RomMarker.NONE, m["u7"]!!.marker)
        assertEquals(RomMarker.INCOMPLETE, m["u8"]!!.marker)
        assertEquals("ON DEVICE", m["u1"]!!.marker.label)
        assertEquals("Two (USA) · 200 B · 2 discs", m["u2"]!!.line())
        // before the device scan there is no plan: nothing is on the device, but a server-ignored unit is already hidden
        val (index, _) = fixture()
        val bare = ServerLibraryModel.rows(index, null).associateBy { it.id }
        assertEquals(RomMarker.NONE, bare["u1"]!!.marker)
        assertNull(bare["u1"]!!.roll)
    }

    @Test fun hiddenRowsShowOnlyWithShowHiddenAndTitlesSortWithArticlesMoved() {
        val rows = markers().values.toList()
        assertFalse(ServerLibraryModel.visible(rows, false).any { it.id == "u6" })
        assertTrue(ServerLibraryModel.visible(rows, true).any { it.id == "u6" })
        val a = unit("a", "nes", "Legend of Zelda, The", listOf("nes/Legend of Zelda, The.nes"))
        val b = unit("b", "nes", "Metroid", listOf("nes/Metroid.nes"))
        val c = unit("c", "nes", "Adventure Island", listOf("nes/Adventure Island.nes"))
        val idx = RomIndexData(true, "", listOf(sf("nes/Legend of Zelda, The.nes", 1), sf("nes/Metroid.nes", 1), sf("nes/Adventure Island.nes", 1)), listOf(a, b, c))
        val order = ServerLibraryModel.visible(ServerLibraryModel.rows(idx, null), false).map { it.id }
        assertEquals(listOf("c", "b", "a"), order) // Adventure, Metroid, The Legend (article moved to the front)
        val sys = ServerLibraryModel.systems(markers().values.toList() + ServerLibraryModel.rows(idx, null))
        assertEquals(listOf(LibSystem("nes", 3), LibSystem("psx", 8)), sys)
        // test4: a system that only exists on this device is listed with 0 games (Sync This System can upload it)
        val withDevice = ServerLibraryModel.systems(markers().values.toList() + ServerLibraryModel.rows(idx, null), listOf("ps2", "PSX", "nes"))
        assertEquals(listOf(LibSystem("nes", 3), LibSystem("ps2", 0), LibSystem("psx", 8)), withDevice)
        assertEquals(listOf(LibSystem("ps2", 0)), ServerLibraryModel.systems(emptyList(), listOf("ps2")))
        val ps2 = ServerLibraryModel.buttons(0, "ps2", RomMode.ON_DEMAND)
        assertTrue(ps2.sync)
    }

    @Test fun liveSearchUsesTheMatchTiers() {
        val units = listOf(
            unit("1", "psx", "Final Fantasy VII", listOf("psx/Final Fantasy VII (USA) (Disc 1).chd")),
            unit("2", "psx", "Final Fantasy VII Remake Demo", listOf("psx/Final Fantasy VII Remake Demo.chd")),
            unit("3", "snes", "Final Fantasy III", listOf("snes/Final Fantasy III (USA).sfc")),
            unit("4", "psx", "Chrono Cross", listOf("psx/Chrono Cross (USA).chd")))
        val idx = RomIndexData(true, "", units.flatMap { u -> u.files.map { sf(it, 10, unit = u.id) } }, units)
        val rows = ServerLibraryModel.rows(idx, null)
        val names = listOf("psx", "snes")
        // exact title (tier 3) comes before the longer title that merely starts with it (tier 4)
        val ff7 = ServerLibraryModel.filter(rows, null, "final fantasy vii", names)
        assertEquals(listOf("1", "2"), ff7.map { it.id })
        // across all systems unless one is selected
        assertEquals(setOf("1", "2", "3"), ServerLibraryModel.filter(rows, null, "final", names).map { it.id }.toSet())
        assertEquals(setOf("3"), ServerLibraryModel.filter(rows, "snes", "final", names).map { it.id }.toSet())
        // a typo still finds it (fuzzy tier), after nothing better
        assertEquals(listOf("4"), ServerLibraryModel.filter(rows, null, "chrnoo cross", names).map { it.id })
        // a system prefix scopes the query, blank lists the system
        assertEquals(listOf("3"), ServerLibraryModel.filter(rows, null, "snes/final", names).map { it.id })
        assertEquals(3, ServerLibraryModel.filter(rows, "psx", "  ", names).size)
        assertTrue(ServerLibraryModel.filter(rows, null, "zzzz", names).isEmpty())
    }

    @Test fun selectionTotalsAndFreeSpaceFooter() {
        val rows = markers().values.toList()
        val t = ServerLibraryModel.totals(rows, setOf("u1", "u2", "nope"))
        assertEquals(SelectionTotals(2, 300L), t)
        assertEquals("2 selected · 300 B · 22.4 GiB free on this device",
            ServerLibraryModel.footer(t, (22.4 * GIB).toLong()))
        assertEquals("0 selected · 1.0 GiB free on this device", ServerLibraryModel.footer(SelectionTotals(0, 0), GIB))
        assertEquals("1 selected · 584.0 MiB · free space unknown", ServerLibraryModel.footer(SelectionTotals(1, 584 * MIB), -1))
    }

    @Test fun getWorksInOffModeWhileFetchMissingAndSyncAreDisabled() {
        val off = ServerLibraryModel.buttons(2, "psx", RomMode.OFF)
        assertTrue(off.get)
        assertFalse(off.fetchMissing)
        assertFalse(off.sync)
        assertEquals("ROM Sync is off for PSX on this device. Turn it on in Library > ROM Sync > Sync Settings.", off.note)
        val on = ServerLibraryModel.buttons(0, "psx", RomMode.ON_DEMAND)
        assertFalse(on.get) // nothing selected
        assertTrue(on.fetchMissing)
        assertTrue(on.sync)
        assertNull(on.note)
        val all = ServerLibraryModel.buttons(1, null, null)
        assertTrue(all.get)
        assertFalse(all.fetchMissing)
        assertFalse(all.sync)
    }

    private fun getPlan(index: RomIndexData, local: List<RomLocalFile>, ids: Set<String>, free: Long, st: RomSyncIndex = RomSyncIndex("https://pc"),
                        hashes: Map<String, String> = emptyMap()) =
        RomSyncPlan.planGet(input(index, local, st, hashes = hashes, free = free), ids)

    @Test fun singlePlainUnitStartsWithoutConfirmationEverythingElseConfirms() {
        val (index, _) = fixture()
        // one missing unit, enough known space: starts at once
        val one = getPlan(index, emptyList(), setOf("u7"), 10 * GIB)
        assertEquals(GetDecision.START, ServerLibraryModel.decideGet(one, 1))
        // two units: confirm
        val two = getPlan(index, emptyList(), setOf("u7", "u1"), 10 * GIB)
        assertEquals(GetDecision.CONFIRM, ServerLibraryModel.decideGet(two, 2))
        // unknown free space: confirm (the plan cannot promise it fits)
        assertEquals(GetDecision.CONFIRM, ServerLibraryModel.decideGet(getPlan(index, emptyList(), setOf("u7"), -1L), 1))
        // a conflicting unit: confirm
        val st = RomSyncIndex("https://pc")
        val conflict = getPlan(index, listOf(lf("psx/Conf (USA).chd", 100)), setOf("u4"), 10 * GIB, st, mapOf("psx/Conf (USA).chd" to "sha256:mine"))
        assertTrue(conflict.actions.any { it.op == RomOp.CONFLICT })
        assertEquals(GetDecision.CONFIRM, ServerLibraryModel.decideGet(conflict, 1))
        // already on the device: nothing to do
        val same = getPlan(index, listOf(lf("psx/Same (USA).chd", 100)), setOf("u1"), 10 * GIB, hashes = mapOf("psx/Same (USA).chd" to "sha256:s"))
        assertEquals(GetDecision.NOTHING, ServerLibraryModel.decideGet(same, 1))
    }

    @Test fun notEnoughSpaceBlocksGetAndNamesIt() {
        val (index, _) = fixture()
        val big = RomIndexData(true, "", listOf(sf("psx/Huge (USA).chd", 5 * GIB, unit = "h")), listOf(unit("h", "psx", "Huge (USA)", listOf("psx/Huge (USA).chd"))))
        val plan = getPlan(big, emptyList(), setOf("h"), 1 * GIB)
        assertEquals(GetDecision.BLOCKED, ServerLibraryModel.decideGet(plan, 1))
        assertTrue(ServerLibraryModel.summary(plan).contains("Not enough space for Huge (USA).chd"))
        // a file that only just fits (margin included) is allowed
        val fits = getPlan(big, emptyList(), setOf("h"), 6 * GIB)
        assertEquals(GetDecision.START, ServerLibraryModel.decideGet(fits, 1))
        assertTrue(index.units.isNotEmpty())
    }

    @Test fun fetchMissingAsksForMissingAndIncompleteUnitsOnly() {
        val rows = markers().values.toList()
        // u2 is half there (INCOMPLETE roll), u7 is missing; u1/u3/u4 are present, u5 removed here, u6 hidden, u8 missing its bin
        val ids = ServerLibraryModel.fetchMissingIds(rows, "PSX")
        assertTrue("u7" in ids)
        assertTrue("u2" in ids)
        assertFalse("u1" in ids)
        assertFalse("u5" in ids)
        assertFalse("u6" in ids)
        assertTrue(ServerLibraryModel.fetchMissingIds(rows, "nes").isEmpty())
    }

    @Test fun queueItemsFollowThePlanAndSkipRenames() {
        val (index, _) = fixture()
        val st = RomSyncIndex("https://pc")
        val plan = getPlan(index, listOf(lf("psx/Conf (USA).chd", 100)), setOf("u4", "u7"), 10 * GIB, st, mapOf("psx/Conf (USA).chd" to "sha256:mine"))
        val items = ServerLibraryModel.queueItems(plan.actions, index) { "/sd/" + it }
        assertTrue(items.none { it.op == "skip" || it.op == "needs_you" })
        val dl = items.filter { it.isDownload }
        assertTrue(dl.any { it.op == "get" && it.path == "psx/Fresh (USA).chd" && it.target == "/sd/psx/Fresh (USA).chd" && it.etag == "\"e\"" })
        assertTrue(dl.any { it.op == "conflict" && it.path == "psx/Conf (USA).chd" })
        assertTrue(items.none { it.op == "conflict" && it.path.contains("(from") })
        assertTrue(items.none { it.isPush }) // an explicit Get never uploads; the renamed copy is pushed by the next pass
        assertTrue(plan.actions.any { it.op == RomOp.CONFLICT && it.moves.isNotEmpty() })
    }

    @Test fun ignoreAddsOneExactDeviceRulePerPathWholeUnitForMultiFileGames() {
        val ff = unit("ff", "psx", "Final Fantasy VII", listOf("psx/FF7 [!] (Disc 1).chd", "psx/FF7 [!] (Disc 2).chd", "psx/FF7.m3u"), kind = "m3u")
        val one = unit("one", "nes", "Star*Game?", listOf("nes/Star*Game?.nes"))
        val other = unit("other", "nes", "Other", listOf("nes/Other.nes"))
        val idx = RomIndexData(true, "", listOf(sf("psx/FF7 [!] (Disc 1).chd", 1), sf("psx/FF7 [!] (Disc 2).chd", 1), sf("psx/FF7.m3u", 1),
            sf("nes/Star*Game?.nes", 1), sf("nes/Other.nes", 1)), listOf(ff, one, other))
        val rows = ServerLibraryModel.rows(idx, null)
        val existing = "*.sav\n" + IgnoreRules.exactRule("psx/FF7.m3u")
        val add = ServerLibraryModel.ignoreRules(rows, setOf("ff", "one"), existing)
        assertEquals(3, add.size)                                        // 2 discs + the game, the m3u rule already there
        val text = ServerLibraryModel.withRules(existing, add)
        assertEquals(5, text.split('\n').size)
        assertTrue(IgnoreRules.parse(text, "device").errors.isEmpty())
        val set = IgnoreRules.layered("", text)
        for (p in ff.files + one.files) assertTrue(p, set.check(p, false).ignored)
        assertTrue(set.check("PSX/ff7 [!] (disc 1).CHD", false).ignored)              // any case
        assertFalse(set.check("psx/FF7 [b] (Disc 1).chd", false).ignored)             // brackets are literal
        assertFalse(set.check("nes/StarXGameY.nes", false).ignored)                    // * and ? are literal
        assertFalse(set.check("nes/Other.nes", false).ignored)
        assertFalse(set.check("snes/FF7.m3u", false).ignored)                          // anchored to its folder
        assertEquals("/gba/a\\ ", IgnoreRules.exactRule("gba/a "))                    // a trailing space survives
        assertTrue(IgnoreRules.layered("", IgnoreRules.exactRule("gba/a ")).check("gba/a ", false).ignored)
        assertTrue(ServerLibraryModel.buttons(2, null, null).ignore)
        assertFalse(ServerLibraryModel.buttons(0, "nes", RomMode.AUTO).ignore)
    }
}
