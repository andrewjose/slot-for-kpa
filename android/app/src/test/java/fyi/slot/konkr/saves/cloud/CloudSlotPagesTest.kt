package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.cloud.android.CloudNotices
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.saves.testutil.testGame
import fyi.slot.konkr.ui.PageCursor
import fyi.slot.konkr.ui.PageSurface
import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageMemory
import fyi.slot.konkr.ui.SlotPageSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Round B (B3): the pages and the pure parts behind them for the manual slots. */
class CloudSlotPagesTest {
    private val done = ArrayList<String>()
    private val session = SlotPageSession(object : PageSurface {
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {}
        override fun dismiss() { done.add("closed") }
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {}
        override fun failed(error: Exception) = throw error
        override fun now() = 0L
    })

    @Before fun forget() = SlotPageMemory.clear()

    private val t: (Long) -> String = { "T$it" }
    private val game = testGame("Zelda.gba", "mGBA")

    private fun labels(p: SlotPage) = p.content().rows.map { it.label }
    private fun startsOn(p: SlotPage) = p.content().let { PageCursor.first(it).row(it)?.label }
    private fun sound(p: SlotPage) = assertEquals(emptyList<String>(), p.content().faults())
    private fun press(p: SlotPage, label: String) {
        session.close()
        session.open(p)
        done.clear()
        session.tap(p.content().rows.indexOfFirst { it.label == label })
    }

    private fun sha(n: Int) = n.toString().repeat(64).take(64)
    private fun key(n: Int) = SlotDecide.key(sha(n))
    private fun meta(n: Int, device: String = "Odin") =
        StateMeta(sha(n), 100, "\"e\"", 7L, device, "v", "mGBA", StateMeta.NO_SAVE, RomIdentity.NONE)
    private fun manual(n: Int) = StateCopy(ManualLayout.path("mGBA", "Zelda", sha(n)), true, 100, meta(n), null)
    private val eject = StateCopy("slot-saves/_states/mGBA/Zelda.state.auto", false, 100, meta(9), null)

    private fun entry(slot: Int, n: Int) = SlotEntry(slot, key(n), 1L, "A", 2L)

    private fun question(free: Int? = 3, slot: Int = 2, g: fyi.slot.konkr.saves.LibraryGame = game) =
        SlotQuestion(g, slot, sha(1), 100, 5L, sha(2), meta(2, "Thor"), "p.png", free)

    // -- Cloud Copies -----------------------------------------------------------------------------

    @Test fun statesAreGroupedBySlotHeadFirstAndTheRestAreOtherStates() {
        // Slot 0: 2 now, 1 before. Slot 4: 3 now, and 2 earlier. 5 is named but not listed. 4 is in no slot.
        val table = SlotTable.EMPTY.withHead(entry(4, 2)).withHead(entry(4, 3)).withHead(entry(0, 1)).withHead(entry(0, 2))
            .withHead(entry(7, 5))
        val got = CloudCopies.bySlot("Zelda", listOf(eject, manual(4), manual(3), manual(2), manual(1)), table)
        assertEquals(
            listOf("9 null", "2 SLOT 1", "1 SLOT 1, EARLIER", "3 SLOT 5", "2 SLOT 5, EARLIER", "4 OTHER STATE"),
            got.map { "${it.copy.meta!!.sha256.take(1)} ${CloudCopies.heading(it)}" },
        )
    }

    @Test fun aHistoryEntryIsNotCalledTheHeadWhenTheHeadIsNotListed() {
        val table = SlotTable.EMPTY.withHead(entry(0, 1)).withHead(entry(0, 2))
        val got = CloudCopies.bySlot("Zelda", listOf(manual(1)), table)
        assertEquals("SLOT 1, EARLIER", CloudCopies.heading(got.single()))
    }

    @Test fun withoutATableEverythingIsAnOtherState() {
        val got = CloudCopies.bySlot("Zelda", listOf(eject, manual(1), manual(2)), null)
        assertEquals(listOf(null, "OTHER STATE", "OTHER STATE"), got.map { CloudCopies.heading(it) })
        assertTrue(got.all { it.slot == null })
    }

    @Test fun theCopiesPageHandsTheSlotOn() {
        val state = CloudPages.Copies(game)
        val table = SlotTable.EMPTY.withHead(entry(1, 1)).withHead(entry(3, 1))
        state.lists = CloudPages.Copies.Lists(emptyList(), emptyList(), 0, listOf(manual(1), manual(2)), null, table)
        val p = CloudPages.copies(state, "Odin", t, { false }, {}, {}, { c, slot -> done.add("${c.meta!!.sha256.take(1)} $slot") })
        sound(p) // the same state in two slots: two rows with keys of their own
        assertEquals(4, p.content().rows.size)
        assertEquals(listOf("SLOT 2 (from Odin)", "SLOT 4 (from Odin)", "OTHER STATE (from Odin)"),
            p.content().rows.drop(1).map { it.lines[0] })
        for ((row, does) in listOf(1 to "1 1", 2 to "1 3", 3 to "2 null")) {
            session.close(); session.open(p); done.clear(); session.tap(row)
            assertEquals(listOf(does), done)
        }
    }

    // -- the picker -------------------------------------------------------------------------------

    private fun targets(vararg why: Pair<Int, SlotWait>, used: Set<Int> = setOf(0, 1, 2)) = (0..9).map { n ->
        SlotTarget(n, ManualSlotPick.SUFFIXES[n], n !in used, if (n in used) 40L + n else 0L, why.toMap()[n])
    }

    @Test fun thePickerStartsOnTheStatesOwnSlot() {
        val p = CloudPages.pickSlot(targets(1 to SlotWait.NOT_SENT, 2 to SlotWait.NOT_IMPORTED), 0, t) { done.add("${it.slot}") }
        sound(p)
        assertEquals((1..10).map { "SLOT $it" } + "BACK", labels(p))
        assertEquals("SLOT 1", startsOn(p))
        assertEquals(listOf("T40", "Not sent yet", "Start the game once", "Empty"), p.content().rows.take(4).map { it.value })
        assertEquals(listOf(true, false, false, true), p.content().rows.take(4).map { it.selectable })
        press(p, "SLOT 4")
        assertEquals(listOf("3"), done)
        press(p, "SLOT 2")
        assertEquals(emptyList<String>(), done)
    }

    @Test fun thePickerElseStartsOnAnEmptySlotElseOnBack() {
        assertEquals("SLOT 4", startsOn(CloudPages.pickSlot(targets(1 to SlotWait.NOT_SENT), 1, t) {}))
        assertEquals("SLOT 4", startsOn(CloudPages.pickSlot(targets(), null, t) {}))
        val full = (0..9).map { SlotTarget(it, ManualSlotPick.SUFFIXES[it], false, 0L, SlotWait.NOT_SENT) }
        assertEquals("BACK", startsOn(CloudPages.pickSlot(full, 3, t) {}))
    }

    @Test fun theConfirmationNamesTheSlotAndPromisesNothingForOtherDevices() {
        val empty = SlotTarget(2, ".state2", true, 0L, null)
        val p = CloudPages.pullState("Zelda", manual(1), empty, unknownRom = false) {}
        assertEquals(listOf("PUT IN SLOT 3", "BACK"), labels(p))
        assertEquals("BACK", startsOn(p))
        val body = p.content().body!!
        assertTrue(body.contains("slot 3") && body.contains("The slot is empty here."))
        assertTrue(body.contains("may keep its own state or ask"))
        assertTrue(CloudUiText.pullStateQuestion("Zelda", manual(1), empty.copy(empty = false)).contains("on the server already"))
        val unknown = CloudPages.pullState("Zelda", manual(1), empty, unknownRom = true) {}
        assertEquals(listOf("PULL ANYWAY", "BACK"), labels(unknown))
        assertEquals(CloudUiText.UNKNOWN_ROM_QUESTION, unknown.content().body)
    }

    // -- the question -----------------------------------------------------------------------------

    private fun page(q: SlotQuestion) = CloudPages.slotQuestion(q, "Odin", CloudPages.Cards(), t,
        choose = { done.add("card $it") }, resolve = { done.add(it.name) })

    @Test fun theQuestionOffersKeepBothOnlyWithAFreeSlot() {
        val p = page(question(free = 3))
        sound(p)
        assertEquals("CHOOSE A SAVE STATE", p.title)
        assertEquals(listOf("KEEP CLOUD", "KEEP THIS DEVICE", "KEEP BOTH", "LATER"), labels(p).drop(2))
        assertEquals("card-device", p.content().let { PageCursor.first(it).row(it)?.key })
        assertEquals(listOf("THIS DEVICE'S STATE (Odin)", "Made T5 · 100 B"), p.content().rows[0].lines)
        assertEquals("CLOUD STATE (from Thor)", p.content().rows[1].lines[0])
        assertEquals(listOf("KEEP CLOUD", "KEEP THIS DEVICE", "LATER"), labels(page(question(free = null))).drop(2))
        for ((label, does) in listOf("KEEP CLOUD" to "KEEP_CLOUD", "KEEP THIS DEVICE" to "KEEP_DEVICE", "KEEP BOTH" to "KEEP_BOTH", "LATER" to "LATER")) {
            press(p, label)
            assertEquals(listOf(does), done)
        }
        assertEquals("cloud-slot:mGBA/Zelda:2", p.id)
    }

    @Test fun aCardAsksOnceMore() {
        for (cloud in listOf(true, false)) {
            val p = CloudPages.confirmSlot("Zelda", cloud) { done.add("ran") }
            sound(p)
            assertEquals(listOf(if (cloud) "USE THE CLOUD STATE" else "KEEP THIS DEVICE'S STATE", "BACK"), labels(p))
        }
    }

    // -- the list of questions --------------------------------------------------------------------

    @Test fun questionsOfGamesGoneOrPausedAreNotListed() {
        val metroid = testGame("Metroid.gba", "mGBA")
        val gone = testGame("Gone.gba", "mGBA")
        val asked = listOf(question(slot = 5), question(slot = 1), question(g = metroid), question(g = gone))
        val now = game.copy(uri = "content://moved")
        val got = SlotQuestionList.filter(asked, listOf(now, metroid)) { false }
        assertEquals(listOf("Metroid 2", "Zelda 1", "Zelda 5"), got.map { "${it.game.saveStem} ${it.slot}" })
        assertEquals("content://moved", got.last().game.uri) // the game as the library has it now
        assertEquals(listOf("Zelda"), SlotQuestionList.filter(asked, listOf(now, metroid)) { it.saveStem == "Metroid" }
            .map { it.game.saveStem }.distinct())
    }

    @Test fun afterAStaleAnswerThePlaceIsAskedAgainAndLaterOnesStayAway() {
        val later = question(slot = 0)
        val asked = question(slot = 1)
        val next = question(slot = 4)
        val again = asked.copy(headSha = sha(7))
        val list = listOf(later, asked, next)
        assertEquals(listOf(again, next), SlotQuestionList.afterStale(list, 1, listOf(later, again, next)))
        assertEquals(listOf(next), SlotQuestionList.afterStale(list, 1, listOf(later, next)))
        assertTrue(SlotQuestionList.afterStale(list, 1, emptyList()).isEmpty())
    }

    // -- notices ----------------------------------------------------------------------------------

    @Test fun newSlotQuestionsAreAnnouncedOncePerGame() {
        val r = StateReport()
        assertNull(CloudNotices.newStateQuestions(r))
        r.slotAsked.add("Zelda")
        assertEquals(CloudNotices.stateChoices(1), CloudNotices.newStateQuestions(r))
        r.asked.add("Zelda")
        r.asked.add("Metroid")
        assertEquals(CloudNotices.stateChoices(2), CloudNotices.newStateQuestions(r))
        assertTrue(CloudNotices.statesSummary(r).contains("3 to choose"))
    }

    @Test fun wordsOfAnAnswer() {
        val done = CloudStates.StateResolve.Done
        assertTrue(CloudUiText.slotResolved(done, "Zelda", SlotChoice.KEEP_CLOUD).contains("Kept the cloud's save state"))
        assertTrue(CloudUiText.slotResolved(done, "Zelda", SlotChoice.KEEP_DEVICE).contains("Kept this device's save state"))
        assertTrue(CloudUiText.slotResolved(done, "Zelda", SlotChoice.KEEP_BOTH).contains("Kept both save states"))
        assertTrue(CloudUiText.slotResolved(CloudStates.StateResolve.Stale, "Zelda", SlotChoice.KEEP_BOTH).contains("changed meanwhile"))
        val why = "the state here is no Polaroid yet; start the game once"
        assertTrue(CloudUiText.slotFailed("Zelda", why).contains(why))
    }

    @Test fun slotsAreCountedFromOne() {
        assertEquals(1, CloudUiText.slotNumber(".state"))
        assertEquals(10, CloudUiText.slotNumber(".state9"))
    }
}
