package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageCursor
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.RowKind
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.saves.cloud.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ROM Sync and Clean Up ROMs pages (SPEC K3a) built with fake state. */
class RomSyncPagesTest {
    private val done = ArrayList<String>()
    private val opened = ArrayList<SlotPage>()

    private val nav = object : PageNav {
        override fun open(page: SlotPage) { opened.add(page); done.add("open " + page.id) }
        override fun replace(page: SlotPage) { opened.add(page) }
        override fun back() { done.add("back") }
        override fun close() { done.add("close") }
        override fun update() {}
        override var busy = false
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {
            done.add("prompt $title")
            onDone("typed")
        }
        override fun isCurrent(page: SlotPage) = true
    }

    private fun PageContent.row(key: String) = rows.first { it.key == key }
    private fun PageContent.labels() = rows.map { it.label }

    private val modes = hashMapOf("psx" to RomMode.ON_DEMAND, "gba" to RomMode.OFF)
    private var checking = false
    private var wifi = true

    private val actions = object : RomHomeActions {
        override fun status() = "Idle. Not synced yet."
        override fun refreshRequests() { done.add("refresh") }
        override fun answerRequest() { done.add("answer") }
        override fun mode(dir: String) = modes.getValue(dir)
        override fun setMode(dir: String, mode: RomMode) { modes[dir] = mode }
        override fun noShelf() { done.add("no shelf") }
        override fun userPaused() = false
        override fun togglePause() { done.add("pause") }
        override fun checking() = checking
        override fun checkNow() { done.add("check") }
        override fun wifiOnly() = wifi
        override fun setWifiOnly(on: Boolean) { wifi = on }
        override fun chargingOnly() = false
        override fun setChargingOnly(on: Boolean) {}
        override fun openIgnore(nav: PageNav) { done.add("ignore") }
        override fun openRemoved(nav: PageNav) { done.add("removed") }
        override fun openLocalOnly(nav: PageNav) { done.add("local") }
        override fun openTransfers(nav: PageNav) { done.add("transfers") }
    }

    private fun homeState() = RomHomeState(
        listOf(RomSystemRow("psx", RomMode.ON_DEMAND, 212, 180, 3), RomSystemRow("gba", RomMode.OFF, 10, 10, 0),
            RomSystemRow("gamecube", RomMode.OFF, 7, 0, 0, known = false)),
        listOf(RomReqEntry("r1", RomReqState.values()[0], "get 2 games")),
        "Server list from 2026-12-21", 2, 0)

    @Test fun home() {
        val page = RomPages.home(homeState(), actions)
        val c = page.content()
        assertEquals("ROM SYNC", c.title)
        assertEquals("Server list from 2026-12-21", c.note)
        assertEquals(listOf("Idle. Not synced yet.", "Request: get 2 games", "PSX", "GBA", "GAMECUBE", "PAUSE", "SYNC NOW",
            "Ignore Rules", "Wi-Fi Only", "Only While Charging", "Answer Debug Requests", "Removed on This Device", "Kept on This Device Only",
            "Transfers"), c.labels())
        assertEquals(RowKind.CHOICE, c.row("system:psx").kind)
        assertEquals("On demand", c.row("system:psx").value)
        assertEquals("212 on server \u00b7 180 here \u00b7 3 new here", c.noteFor(c.row("system:psx")))
        assertEquals("No shelf", c.row("system:gamecube").value)
        assertEquals("2", c.row("Removed on This Device").value)
        assertEquals("On", c.row("Wi-Fi Only").value)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
    }

    @Test fun debugRequestsAreAskedForWithASwitchThatStartsOff() {
        val prefs = RomSyncPrefs(MemoryKeyValueStore())
        assertFalse(prefs.remoteReport)
        val act = object : RomHomeActions by actions {
            override fun remoteReport() = prefs.remoteReport
            override fun setRemoteReport(on: Boolean) { prefs.remoteReport = on }
        }
        val page = RomPages.home(homeState(), act)
        val row = page.content().row("Answer Debug Requests")
        assertEquals(RowKind.TOGGLE, row.kind)
        assertEquals("Off", row.value)
        assertEquals("Your PC can ask for status and the Debug Log. They go to your own server only.", page.content().noteFor(row))
        row.press(nav)
        assertTrue(prefs.remoteReport)
        assertEquals("On", page.content().row("Answer Debug Requests").value)
        assertTrue(page.content().faults().toString(), page.content().faults().isEmpty())
    }

    @Test fun gamesThatDifferAreARowAndAPage() {
        val list = listOf(RomNeedsYou("gba/A.gba", RomSyncPlan.CHANGED_REASON))
        val act = object : RomHomeActions by actions {
            override fun openNeedsYou(nav: PageNav) { done.add("needs you") }
        }
        val home = RomPages.home(homeState().also { it.needsYou = list }, act).content()
        assertEquals("1", home.row("Needs You").value)
        home.row("Needs You").press(nav)
        val c = RomPages.needsYou(list, { done.add("library") }, { done.add("leave") }).content()
        c.row("needs:gba/A.gba").press(nav)
        assertEquals(listOf("needs you", "library"), done)
        assertTrue(home.faults().toString() + c.faults(), home.faults().isEmpty() && c.faults().isEmpty())
        assertTrue(RomPages.needsYou(emptyList(), {}, {}).content().faults().isEmpty())
    }

    @Test fun nowIsTheFirstRowAndFollowsTheWork() {
        var now = "Checking ROMs"
        val act = object : RomHomeActions by actions {
            override fun now() = now
        }
        val page = RomPages.home(homeState(), act)
        var first = page.content().rows.first()
        assertEquals("NOW", first.label)
        assertEquals("Checking ROMs", first.value)
        assertTrue(!first.selectable)
        now = "Everything is up to date"
        first = page.content().rows.first()
        assertEquals("Everything is up to date", first.value)
        assertTrue(page.content().faults().isEmpty())
    }

    @Test fun systemRowsStepBothWaysAndAnUnknownFolderOnlyTells() {
        val state = homeState()
        fun row(key: String) = RomPages.home(state, actions).content().row(key)
        row("system:psx").step(1)
        assertEquals(RomMode.AUTO, modes["psx"])
        row("system:psx").step(-1)
        assertEquals(RomMode.ON_DEMAND, modes["psx"])
        row("system:gba").press(nav)
        assertEquals(RomMode.ON_DEMAND, modes["gba"])
        row("Wi-Fi Only").press(nav)
        assertEquals(false, wifi)
        row("system:gamecube").press(nav)
        assertEquals(listOf("no shelf"), done)
    }

    @Test fun theCheckRowKeepsItsPlaceWhileChecking() {
        checking = true
        val c = RomPages.home(homeState(), actions).content()
        assertEquals("SYNCING...", c.row("check").label)
        assertTrue(c.row("check").selectable)
    }

    @Test fun ignoreRules() {
        val state = RomIgnoreState(listOf("*.sav", "[bad"), listOf("device:2 [bad: broken"))
        var added = 0
        val page = RomPages.ignore(state, object : RomIgnoreActions {
            override fun add() { added++ }
            override fun test(nav: PageNav) {}
            override fun askRemove(nav: PageNav, rule: String) { done.add("remove $rule") }
            override fun serverList(nav: PageNav) {}
            override fun builtInList(nav: PageNav) {}
            override fun leave(nav: PageNav) { done.add("leave") }
        })
        var c = page.content()
        assertEquals("2 rule(s), 1 invalid and ignored. Tap a rule to remove it.", c.note)
        assertEquals(listOf("New Rule", "ADD RULE", "Test a Path", "TEST THE PATH", "*.sav", "[bad", "SERVER LIST",
            "BUILT-IN LIST", "BACK"), c.labels())
        assertEquals("device:2 [bad: broken", c.row("rule:1").lines[1])
        state.message = "Type a rule first."
        assertEquals("Type a rule first.", page.content().problem)
        c.row("New Rule").press(nav)
        assertEquals("typed", state.newRule)
        assertNull(state.message)
        c.row("ADD RULE").press(nav)
        assertEquals(1, added)
        c.row("rule:0").press(nav)
        c.onBack!!.invoke(nav)
        assertEquals(listOf("prompt New Rule", "remove *.sav", "leave"), done)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
    }

    @Test fun theIgnorePageShowsThePcListFirst() {
        val state = RomIgnoreState(emptyList(), emptyList())
        state.pc = RomUiText.pcCard("KPA", RomPcList("KPA", ".slotignore", "/ps2/"))
        var opened = 0
        val c = RomPages.ignore(state, object : RomIgnoreActions {
            override fun pcList(nav: PageNav) { opened++ }
            override fun add() {}
            override fun test(nav: PageNav) {}
            override fun askRemove(nav: PageNav, rule: String) {}
            override fun serverList(nav: PageNav) {}
            override fun builtInList(nav: PageNav) {}
            override fun leave(nav: PageNav) {}
        }).content()
        assertEquals(listOf("PC list for KPA", "1 rule(s) in effect"), c.row("pc-rules").lines)
        c.row("pc-rules").press(nav)
        assertEquals(1, opened)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
    }

    @Test fun aLongTestResultGetsItsOwnPage() {
        val state = RomIgnoreState(emptyList(), emptyList())
        RomPages.showTest(nav, state, "gba/A.sav: kept (no rule matches)")
        assertEquals("gba/A.sav: kept (no rule matches)", state.message)
        assertTrue(opened.isEmpty())
        val long = "psx/Some Folder/Another/disc.sav: skipped because folder psx/Some Folder is skipped by device rule 3. " +
            "A ! rule cannot bring back a file inside a skipped folder."
        RomPages.showTest(nav, state, long)
        assertNull(state.message)
        assertEquals(long, opened.single().content().body)
    }

    @Test fun removeRuleStartsOnCancel() {
        val c = RomPages.removeRule("*.sav") { done.add("remove") }.content()
        assertEquals(listOf("CANCEL", "REMOVE"), c.labels())
        assertEquals(RowKind.DANGER, c.rows[1].kind)
        assertEquals(0, PageCursor.first(c).selected)
    }

    @Test fun longListsHaveNoRows() {
        val c = RomPages.rulesText("rom-rules-built-in", "BUILT-IN RULES", "a\nb").content()
        assertEquals("a\nb", c.body)
        assertTrue(c.rows.isEmpty())
    }

    @Test fun removedAndLocalOnly() {
        val entries = arrayListOf(RomRemovedEntry("psx/A.chd", 1048576L, null, "2026-12-01T10:00:00Z", "local"))
        val page = RomPages.removed({ entries }, { entries.remove(it) }, { done.add("leave") })
        val c = page.content()
        assertEquals(listOf("psx/A.chd", "BACK"), c.labels())
        assertTrue(c.rows[0].lines[1].endsWith("removed 2026-12-01"))
        c.rows[0].press(nav)
        assertEquals(listOf("BACK"), page.content().labels())
        assertTrue(page.content().body!!.startsWith("Nothing was removed here."))

        val local = RomPages.localOnly({ listOf("gba/B.gba") }, { done.add("allow $it") }, { done.add("leave") }).content()
        assertEquals(listOf("gba/B.gba", "Tap to allow upload"), local.rows[0].lines)
        local.rows[0].press(nav)
        assertEquals(listOf("allow gba/B.gba"), done)
    }

    private fun item(id: String, state: RomQState) =
        RomQueueItem(id, "get", "psx/$id.chd", null, 5, "\"e\"", "sha256:aa", "/x/$id.chd", state = state)

    @Test fun transfers() {
        val items = listOf(item("q1", RomQState.DONE), item("q2", RomQState.QUEUED))
        val c = RomPages.transfers({ items }, { done.add("open " + it.id) }, { done.add("clear") }, { done.add("cancel") }).content()
        assertEquals("2 transfer(s). Tap one for its actions.", c.note)
        assertEquals(listOf("q2.chd", "q1.chd", "CLEAR FINISHED", "CANCEL ALL", "BACK"), c.labels())
        assertEquals(RowKind.DANGER, c.row("CANCEL ALL").kind)
        c.rows[0].press(nav)
        assertEquals(listOf("open q2"), done)
        val empty = RomPages.transfers({ emptyList() }, {}, {}, {}).content()
        assertEquals("No transfers.", empty.note)
        assertEquals("CLEAR FINISHED", empty.rows[PageCursor.first(empty).selected].label)
    }

    @Test fun transferActionsByState() {
        val act = object : RomTransferActions {
            override fun pause(nav: PageNav) {}
            override fun resume(nav: PageNav) {}
            override fun retry(nav: PageNav) {}
            override fun cancel(nav: PageNav) {}
        }
        fun page(state: RomQState) = RomPages.transfer(item("q", state), act).content()
        assertEquals(listOf("PAUSE", "CANCEL", "CLOSE"), page(RomQState.QUEUED).labels())
        assertEquals(listOf("RESUME", "CANCEL", "CLOSE"), page(RomQState.PAUSED).labels())
        assertEquals(listOf("RETRY", "CLOSE"), page(RomQState.FAILED).labels())
        assertEquals(listOf("CLOSE"), page(RomQState.DONE).labels())
        val running = page(RomQState.RUNNING)
        assertEquals(listOf("CANCEL", "CLOSE"), running.labels())
        assertEquals("CLOSE", running.rows[PageCursor.first(running).selected].label)
    }

    private val game = RomCleanUpItem("u1", "psx", "A Very Long Game Title That Goes On (Disc 1)", emptyList(), 1048576L, null)

    @Test fun cleanUpList() {
        val ticks = RomTicks(listOf(game))
        var confirmed: List<RomCleanUpItem>? = null
        val page = RomPages.cleanUpList(ticks, emptyList(), listOf("gba")) { confirmed = it }
        var c = page.content()
        assertEquals("NO LONGER ON THE SERVER", c.title)
        assertTrue(c.body!!.contains("Not checked: the ROM folder for GBA"))
        assertEquals("[ ] Select all", c.rows[0].label)
        assertEquals("[ ] " + game.title, c.rows[1].label)
        assertEquals(0, PageCursor.first(c).selected)
        c.row("REMOVE SELECTED").press(nav)
        assertEquals("Tick at least one game first.", page.content().problem)
        assertNull(confirmed)
        c.rows[1].press(nav)
        c = page.content()
        assertNull(c.problem)
        assertEquals("[x] " + game.title, c.rows[1].label)
        assertEquals("[x] Select all", c.rows[0].label)
        c.row("REMOVE SELECTED").press(nav)
        assertEquals(listOf(game), confirmed)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
    }

    @Test fun cleanUpSelectAllTicksAndClearsEveryGame() {
        val items = listOf(game, game.copy(title = "Second Game"))
        val ticks = RomTicks(items)
        val page = RomPages.cleanUpList(ticks, emptyList(), emptyList()) {}
        page.content().rows[0].press(nav)
        assertEquals(items, ticks.chosen())
        assertEquals("[x] Select all", page.content().rows[0].label)
        page.content().rows[0].press(nav)
        assertTrue(ticks.chosen().isEmpty())
    }

    @Test fun cleanUpQuestionsStartOnTheSafeRow() {
        val confirm = RomPages.cleanUpConfirm(listOf(game)) {}.content()
        assertEquals(listOf("CANCEL", "REMOVE"), confirm.labels())
        assertEquals(0, PageCursor.first(confirm).selected)
        val warn = RomPages.cleanUpWarning(listOf("psx")) {}.content()
        assertEquals(listOf("BACK", "SHOW ANYWAY"), warn.labels())
        assertEquals(RomCleanUp.suspectText(listOf("psx")), warn.body)
        assertTrue(RomPages.cleanUpBusy("Removing files").content().rows.none { it.selectable })
    }

    @Test fun cleanUpResult() {
        val clean = RomPages.cleanUpResult(RomRemoveReport(1, 2, 1048576L, emptyList())).content()
        assertEquals(listOf("Removed", "Freed", "OK"), clean.labels())
        assertEquals("2 files", clean.rows[0].value)
        assertNull(clean.note)
        val mixed = RomRemoveReport(1, 1, 0L, listOf("a", "b", "c"), listOf("A"), 2)
        val c = RomPages.cleanUpResult(mixed).content()
        assertEquals(listOf("Removed", "Freed", "Could not delete", "Kept (changed here)", "OK"), c.labels())
        assertEquals("1 file", c.row("Could not delete").value)
        assertEquals("1 game", c.row("Kept (changed here)").value)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
        assertEquals("Removed 1 file(s); 1 could not be deleted and stay listed. Kept 1 game changed on this device " +
            "since the list; their files were not deleted.", RomUiText.removalText(mixed))
    }
}
