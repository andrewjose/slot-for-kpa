package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotNoticeTest {
    private val logged = ArrayList<String>()
    private val queue = NoticeQueue { logged.add(it) }

    private fun front(now: Long = 0) = queue.setFront(true, now)
    private fun flash(title: String, topic: String = "") = Notice(NoticeKind.FLASH, title, topic = topic)
    private fun note(title: String, topic: String = "") = Notice(NoticeKind.NOTICE, title, topic = topic)
    private fun problem(title: String, topic: String = "") = Notice(NoticeKind.PROBLEM, title, topic = topic)
    private fun busy(title: String, topic: String) = Notice(NoticeKind.PROGRESS, title, topic = topic)
    private fun post(notice: Notice, now: Long = 0) = queue.post(notice, now)
    private fun shown(now: Long) = queue.advance(now)?.title

    // --- timing --------------------------------------------------------------------------------

    @Test fun timeFollowsTheKindAndTheLength() {
        assertEquals(1600L, flash("x".repeat(32)).durationMs)
        assertEquals(2500L, note("x").durationMs)
        assertEquals(1500L + 55 * 40, Notice(NoticeKind.NOTICE, "x".repeat(30), "y".repeat(10)).durationMs)
        assertEquals(6000L, note("x".repeat(200)).durationMs)
        assertEquals(5000L, problem("x").durationMs)
        assertEquals(6000L, problem("x".repeat(200)).durationMs)
        assertEquals(60_000L, busy("x", "t").durationMs)
    }

    @Test fun aNoticeEndsAtItsTime() {
        front()
        post(flash("Saved"))
        assertEquals("Saved", shown(1599))
        assertEquals(1600L, queue.nextChangeAt())
        assertNull(shown(1600))
        assertNull(queue.nextChangeAt())
    }

    // --- rule 1: one on screen, three wait ----------------------------------------------------

    @Test fun aNewOneWaitsItsTurnInOrder() {
        front()
        post(flash("a"))
        post(flash("b"))
        post(flash("c"))
        assertEquals("a", shown(0))
        assertEquals("b", shown(1600))
        assertEquals("c", shown(3200))
        assertNull(shown(4800))
    }

    // --- rule 2: topics -------------------------------------------------------------------------

    @Test fun aTopicReplacesTheOneShowingAtOnce() {
        front()
        post(flash("Shader: A", "shader"))
        post(flash("Shader: B", "shader"), 1000)
        assertEquals("Shader: B", shown(1000))
        assertEquals(2600L, queue.nextChangeAt())
    }

    @Test fun aTopicReplacesTheWaitingOneInPlace() {
        front()
        post(flash("a"))
        post(flash("Shader: A", "shader"))
        post(flash("c"))
        post(flash("Shader: B", "shader"))
        assertEquals("Shader: B", shown(1600))
        assertEquals("c", shown(3200))
    }

    // --- rule 3: the same text -----------------------------------------------------------------

    @Test fun theSameTextRestartsAndIsNotQueued() {
        front()
        repeat(5) { post(problem("Eject the game first"), it * 100L) }
        assertEquals("Eject the game first", shown(5399))
        assertNull(shown(5400))
    }

    @Test fun theSameTextAsAWaitingOneIsQueuedOnce() {
        front()
        post(flash("a"))
        post(flash("b"))
        post(flash("b"))
        assertEquals("b", shown(1600))
        assertNull(shown(3200))
    }

    // --- rule 4: stale -------------------------------------------------------------------------

    @Test fun outOfSightAFlashOrNoticeOlderThanFourSecondsIsDropped() {
        post(flash("f"), 100)
        post(note("n"), 100)
        post(problem("e"), 100)
        front(4101)
        assertEquals("e", shown(4101))
        assertNull(shown(9101))
    }

    @Test fun fourSecondsOldStillShows() {
        post(note("n"), 1000)
        front(5000)
        assertEquals("n", shown(5000))
    }

    /** A notice shows for up to 6 s: the one behind it is never dropped for having waited for it. */
    @Test fun theOneShowingNeverMakesTheNextOneStale() {
        front()
        post(note("Share Core Saves: On".padEnd(60, '.')))
        post(note("Game saved"), 300)
        post(flash("Label updated"), 300)
        assertEquals("Game saved", shown(4800))
        assertEquals("Label updated", shown(7300))
        assertNull(shown(8900))
        assertTrue(logged.isEmpty())
    }

    /** Its age counts from the end of the one before it, also when that one ends out of sight. */
    @Test fun behindAHiddenNoticeTheFourSecondsStartWhenItEnds() {
        front()
        post(note("a"))
        post(note("b"), 100)
        queue.setFront(false, 200)
        front(6500)
        assertEquals("b", shown(6500))
        queue.setFront(false, 6600)
        post(note("c"), 6700)
        front(9000 + NoticeQueue.STALE_MS + 1)
        assertNull(shown(9000 + NoticeQueue.STALE_MS + 1))
    }

    /** Until its sender names a kind, a text must not vanish behind a longer one: it may be about a save. */
    @Test fun aTextWithNoKindIsNeverStale() {
        front()
        post(problem("x".repeat(200)))
        post(Notice.parse("That file is not a slot. saves zip"), 100)
        queue.setFront(false, 200)
        post(Notice.parse("Planning..."), 300)
        front(9000)
        assertEquals("x".repeat(200), shown(9000))
        assertEquals("That file is not a slot. saves zip", shown(15_000))
        assertNull(shown(21_000))
    }

    @Test fun aTextWithNoKindGivesWayToAProblemOnlyAndIsLogged() {
        front()
        post(problem("showing"))
        post(Notice.parse("plain"))
        post(problem("e1"))
        post(flash("f"))
        post(problem("e2"))
        assertTrue("the flash went", logged.isEmpty())
        post(problem("e3"))
        assertEquals(listOf("Notice not shown: plain"), logged)
        assertEquals("e1", shown(5000))
    }

    /** "Cloud save restored" behind a long notice: the player must still hear that the save changed. */
    @Test fun keptNewsIsNotStaleAndIsLoggedWhenItCannotShow() {
        front()
        post(problem("x".repeat(200)))
        val news = Notice.parse("K\u001f\u001fCloud save restored\u001fZelda")
        assertEquals(Notice(NoticeKind.NOTICE, "Cloud save restored", "Zelda", kept = true), news)
        post(news, 100)
        assertEquals("Cloud save restored", shown(6000))
        assertNull(shown(12_000))
        queue.setFront(false, 12_000)
        post(news, 13_000)
        front(60_000)
        assertNull(shown(60_000))
        assertEquals(listOf("Notice not shown: Cloud save restored Zelda"), logged)
    }

    // --- rule 5: a full queue ------------------------------------------------------------------

    @Test fun theOldestFlashOrNoticeGoesFirst() {
        front()
        post(flash("showing"))
        post(flash("old"))
        post(note("n"))
        post(problem("e1"))
        post(problem("e2"))
        assertEquals("n", shown(1600))
        assertEquals("e1", shown(1600 + 2500))
        assertEquals("e2", shown(1600 + 2500 + 5000))
    }

    @Test fun aProblemIsNeverDroppedForANotice() {
        front()
        post(problem("showing"))
        post(problem("e1"))
        post(problem("e2"))
        post(problem("e3"))
        post(note("n"))
        assertEquals("e1", shown(5000))
        assertEquals("e2", shown(10_000))
        assertEquals("e3", shown(15_000))
        assertNull(shown(20_000))
        assertTrue(logged.isEmpty())
    }

    @Test fun amongProblemsOnlyTheOldestGivesWayAndIsLogged() {
        front()
        post(problem("showing"))
        listOf("e1", "e2", "e3", "e4").forEach { post(problem(it)) }
        assertEquals("e2", shown(5000))
        assertEquals(listOf("Notice not shown: e1"), logged)
    }

    /** "A save was replaced" is told even after a night of failed syncs. */
    @Test fun aKeptProblemOutlivesTheOtherProblemsUntilItIsSeen() {
        val replaced = Notice.parse("EK\u001f\u001fCloud save replaced this device's\u001fZelda")
        assertEquals(Notice(NoticeKind.PROBLEM, "Cloud save replaced this device's", "Zelda", kept = true), replaced)
        post(replaced)
        listOf("e1", "e2", "e3", "e4").forEachIndexed { i, title -> post(problem(title), 1000L * i) }
        front(8 * 3_600_000L)
        assertEquals(replaced.title, shown(8 * 3_600_000L))
        assertEquals("e3", shown(8 * 3_600_000L + 5000))
        assertTrue("Notice not shown: ${replaced.title} Zelda" !in logged)
    }

    // --- rule 6: not in front ------------------------------------------------------------------

    @Test fun nothingShowsWhileNotInFrontAndAProblemIsLogged() {
        post(problem("Couldn't save"))
        post(note("n"))
        assertNull(shown(0))
        assertEquals(listOf("Notice while slot is not in front: Couldn't save"), logged)
    }

    /** onActivityResult runs before onResume: what it says must not be lost. */
    @Test fun aNoticePostedJustBeforeTheWindowReturnsShowsInFull() {
        post(flash("Label updated"), 100)
        front(300)
        assertEquals("Label updated", shown(300))
        assertEquals(1900L, queue.nextChangeAt())
    }

    @Test fun oldNewsIsNotShownOnReturnButAProblemIs() {
        post(note("n"))
        post(Notice.parse("plain"))
        post(problem("e"))
        front(3_600_000)
        assertEquals("e", shown(3_600_000))
        assertNull(shown(3_605_000))
        assertTrue(logged.contains("Notice not shown: plain"))
        assertTrue("Notice not shown: e" !in logged)
    }

    @Test fun aTextWithNoKindStillShowsAfterAShortAbsence() {
        post(Notice.parse("plain"))
        front(10_000)
        assertEquals("plain", shown(10_000))
    }

    @Test fun identicalProblemsOutOfSightCollapse() {
        repeat(5) { post(problem("Couldn't save"), it * 60_000L) }
        front(600_000)
        assertEquals("Couldn't save", shown(600_000))
        assertNull(shown(605_000))
    }

    @Test fun theBoundOutOfSightDropsTheOldestProblemAndLogsIt() {
        listOf("e1", "e2", "e3", "e4").forEachIndexed { i, title -> post(problem(title), i * 60_000L) }
        assertTrue(logged.contains("Notice not shown: e1"))
        front(600_000)
        assertEquals("e2", shown(600_000))
        assertEquals("e3", shown(605_000))
        assertEquals("e4", shown(610_000))
        assertNull(shown(615_000))
    }

    @Test fun aProblemNotYetSeenOutlivesSeveralAbsences() {
        front()
        post(problem("first"))
        post(problem("second"))
        queue.setFront(false, 100)
        front(60_000)
        assertEquals("first", shown(60_000))
        queue.setFront(false, 61_000)
        front(200_000)
        assertEquals("first", shown(200_000))
        assertEquals("second", shown(205_000))
    }

    @Test fun aWindowSwitchKeepsTheNoticeForTheRestOfItsTime() {
        front()
        post(note("n"))
        queue.setFront(false, 500)
        assertNull(shown(500))
        front(600)
        assertEquals("n", shown(600))
        assertEquals(2500L, queue.nextChangeAt())
    }

    @Test fun aProblemWaitingInSightSurvivesAShortSwitch() {
        front()
        post(problem("x".repeat(200)))
        post(problem("e1".padEnd(200, '.')))
        post(problem("e2"))
        queue.setFront(false, 11_000)
        front(11_100)
        assertEquals("e1".padEnd(200, '.'), shown(11_100))
        assertEquals("e2", shown(17_100))
    }

    /** A picker or the screen going off right after a failure must not use up its time. */
    @Test fun aProblemHiddenWhileShowingShowsAgainInFull() {
        front()
        post(problem("Couldn't save"))
        assertEquals("Couldn't save", shown(100))
        queue.setFront(false, 200)
        assertNull(shown(7000))
        front(8000)
        assertEquals("Couldn't save", shown(8000))
        assertEquals(13_000L, queue.nextChangeAt())
        queue.setFront(false, 9000)
        front(60_000)
        assertEquals("Couldn't save", shown(60_000))
        assertNull(shown(65_000))
        assertTrue(logged.isEmpty())
    }

    @Test fun aReplacementOutOfSightStartsItsTimeWhenSeen() {
        front()
        post(flash("A", "shader"))
        queue.setFront(false, 100)
        post(flash("B", "shader"), 200)
        front(2000)
        assertEquals("B", shown(2000))
        assertEquals(3600L, queue.nextChangeAt())
    }

    // --- progress ------------------------------------------------------------------------------

    @Test fun aResultReplacesItsProgress() {
        front()
        post(busy("Planning", "plan"))
        assertEquals("Planning", shown(30_000))
        post(note("3 files added", "plan"), 30_000)
        assertEquals("3 files added", shown(30_000))
        assertNull(shown(40_000))
    }

    @Test fun anotherNoticeShowsOverProgressWhichThenReturns() {
        front()
        post(busy("Syncing", "sync"))
        post(flash("Screenshot saved"), 1000)
        assertEquals("Screenshot saved", shown(1000))
        assertEquals("Syncing", shown(2600))
    }

    @Test fun progressEndsAtItsSafetyLimit() {
        front()
        post(busy("Syncing", "sync"))
        assertEquals(60_000L, queue.nextChangeAt())
        assertNull(shown(60_000))
    }

    @Test fun clearEndsProgressWithoutANotice() {
        front()
        post(busy("Planning", "plan"))
        queue.clear("plan")
        assertNull(shown(0))
    }

    @Test fun newWorkReplacesTheLastResultOfItsTopic() {
        front()
        post(note("Sync done", "sync"))
        post(busy("Syncing", "sync"), 100)
        assertEquals("Syncing", shown(100))
    }

    // --- wire format ---------------------------------------------------------------------------

    @Test fun wireFieldsAreKindTopicTitleHint() {
        assertEquals(
            Notice(NoticeKind.PROBLEM, "Couldn't save", "Storage may be full", "save"),
            Notice.parse("E\u001fsave\u001fCouldn't save\u001fStorage may be full"),
        )
        assertEquals(Notice(NoticeKind.FLASH, "Saved"), Notice.parse("F\u001f\u001fSaved\u001f"))
    }

    @Test fun aPlainTextIsGuessedAsTheMessagePollDid() {
        assertEquals(Notice(NoticeKind.NOTICE, "Disc 2 of 3", unsorted = true), Notice.parse("Disc 2 of 3"))
        assertEquals(
            Notice(NoticeKind.PROBLEM, "Couldn't save controls.", "No space left (os error 28)"),
            Notice.parse("Couldn't save controls.\nNo space left (os error 28)"),
        )
        assertEquals(NoticeKind.NOTICE, Notice.guess("Checking the server...").kind)
        assertEquals(NoticeKind.PROBLEM, Notice.guess("Check the folder.").kind)
    }

    /** Texts the app sends today that the old word list took for plain news. */
    @Test fun aLossIsAProblemWhateverItsWords() {
        listOf(
            "Something went wrong with the import. No save was deleted.",
            "Save states not synced: the time cap is used up. Press SYNC NOW to continue.",
            "The cloud save state didn't load here, so Tetris started from its save.",
            "3 file(s) could not be renamed for a conflict and were left alone.",
            "Something went wrong. Some files may not have been removed.",
            "2 cloud saves need your choice: Settings > Library > Cloud Saves.",
            "Couldn't sync: the server's answer could not be read…",
        ).forEach { assertEquals(it, NoticeKind.PROBLEM, Notice.guess(it).kind) }
        assertEquals(NoticeKind.NOTICE, Notice.guess("Checking the server...").kind)
    }

    @Test fun aMalformedWireTextIsStillReadable() {
        assertEquals("Z t Title hint", Notice.parse("Z\u001ft\u001fTitle\u001fhint").title)
        assertEquals("a b", Notice.parse("a\u001fb").title)
    }

    @Test fun theWordingPolicyNeverSeesAnEmptyHint() {
        val rewrite = { text: String -> if (text.isEmpty()) "Done." else text.uppercase() }
        assertEquals(Notice(NoticeKind.FLASH, "SAVED", "", "t"), Notice.parse("F\u001ft\u001fsaved\u001f", rewrite))
    }

    // --- hosts ---------------------------------------------------------------------------------

    private val hosts = NoticeHosts<String, String>()

    @Test fun theNewestDialogOfTheResumedActivityIsInFront() {
        hosts.add("main", "M", dialog = false)
        assertNull(hosts.front())
        hosts.resumed("M")
        assertEquals("main", hosts.front())
        hosts.add("page", "M", dialog = true)
        hosts.add("confirm", "M", dialog = true)
        assertEquals("confirm", hosts.front())
        hosts.remove("confirm")
        assertEquals("page", hosts.front())
        hosts.remove("page")
        assertEquals("main", hosts.front())
    }

    @Test fun anActivityOnTopTakesOverFromADialogBeneath() {
        hosts.add("main", "M", dialog = false)
        hosts.resumed("M")
        hosts.add("page", "M", dialog = true)
        hosts.paused("M")
        assertNull(hosts.front())
        hosts.add("apps", "A", dialog = false)
        hosts.resumed("A")
        assertEquals("apps", hosts.front())
        hosts.paused("A")
        hosts.resumed("M")
        assertEquals("page", hosts.front())
        hosts.destroyed("A")
        assertEquals("page", hosts.front())
    }

    /** SlotKeys.afterClose: only a page with nothing else open hands its keys to the screen under it. */
    @Test fun aClosingPageKnowsOfAnotherPageOverTheSameActivity() {
        hosts.add("main", "M", dialog = false)
        hosts.add("page", "M", dialog = true)
        assertTrue(!hosts.hasOtherDialog("M", "page"))
        hosts.add("confirm", "M", dialog = true)
        assertTrue(hosts.hasOtherDialog("M", "confirm"))
        assertTrue(hosts.hasOtherDialog("M", "page"))
        hosts.remove("page")
        assertTrue(!hosts.hasOtherDialog("M", "confirm"))
        hosts.add("other", "A", dialog = true)
        assertTrue(!hosts.hasOtherDialog("M", "confirm"))
    }

    @Test fun aRecreatedActivityLeavesNoWindowBehind() {
        hosts.add("old", "M1", dialog = false)
        hosts.resumed("M1")
        hosts.add("oldPage", "M1", dialog = true)
        hosts.paused("M1")
        hosts.destroyed("M1")
        hosts.add("new", "M2", dialog = false)
        hosts.resumed("M2")
        assertEquals("new", hosts.front())
    }

    // --- the shared queue ----------------------------------------------------------------------

    @Test fun postingFromManyThreadsKeepsTheLimits() {
        front()
        val threads = (0 until 8).map { t ->
            Thread { repeat(200) { queue.post(problem("$t-$it"), 0) } }
        }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        var count = 0
        var now = 0L
        while (queue.advance(now) != null) {
            count++
            now += 5000
        }
        assertEquals(1 + NoticeQueue.MAX_WAITING, count)
    }
}
