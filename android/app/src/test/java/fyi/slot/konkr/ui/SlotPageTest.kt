package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SlotPageTest {
    private class Surface : PageSurface {
        var shown: PageContent? = null
        var newPages = 0
        var clock = 0L
        var open = false
        var prompted: ((String) -> Unit)? = null
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {
            shown = content
            open = true
            if (newPage) newPages++
        }
        override fun dismiss() { open = false }
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {
            prompted = onDone
        }
        override fun now() = clock
    }

    private var backedOut = 0
    private var closed = 0
    private val surface = Surface()
    private val session = SlotPageSession(surface, onClosed = { closed++ }) { backedOut++ }

    @Before fun forget() = SlotPageMemory.clear()

    private fun label() = session.cursor!!.row(session.content!!)?.label

    private fun list(id: String, count: Int) = SlotPage.menu(id, "LIST") {
        repeat(count) { action("Row $it") {} }
    }

    @Test fun jsonOfEveryRowKind() {
        val page = SlotPage.menu("all", "ALL") {
            note("A \"note\"")
            action("Go") {}
            nav("Saves", count = 3) {}
            toggle("Wi-Fi Only", { true }) {}
            choice("Mode", listOf("Manual", "Automatic"), { 1 }, note = "Checks before a launch") {}
            danger("Delete", enabled = false) {}
            info("Server", "ready")
            card(listOf("This device", "today"), picture = Any(), key = "here") {}
            tick("Old Game", { true }) {}
            text("User", { "sam" }) {}
            text("Password", { "hunter2" }, secret = true) {}
            busy("Syncing")
            help("Long\nhelp")
            legend(PageKey.X, "Refresh") {}
        }
        val rows = listOf(
            """{"kind":"action","key":"Go","label":"Go"}""",
            """{"kind":"nav","key":"Saves","label":"Saves","value":"3"}""",
            """{"kind":"toggle","key":"Wi-Fi Only","label":"Wi-Fi Only","value":"On"}""",
            """{"kind":"choice","key":"Mode","label":"Mode","value":"Automatic","note":"Checks before a launch"}""",
            """{"kind":"danger","key":"Delete","label":"Delete","enabled":false}""",
            """{"kind":"info","key":"Server","label":"Server","value":"ready"}""",
            """{"kind":"card","key":"here","label":"This device","lines":["This device","today"],"picture":true}""",
            """{"kind":"tick","key":"Old Game","label":"Old Game","value":"•"}""",
            """{"kind":"text","key":"User","label":"User","value":"sam"}""",
            """{"kind":"text","key":"Password","label":"Password","value":"••••••"}""",
            """{"kind":"busy","key":"busy","label":"Syncing"}""",
        )
        assertEquals(
            """{"id":"all","title":"ALL","note":"A \"note\"","help":"Long\nhelp","rows":[""" +
                rows.joinToString(",") + """],"keys":[{"key":"X","word":"Refresh"}]}""",
            page.toJson(),
        )
        assertTrue(page.content().faults().isEmpty())
    }

    @Test fun scrollOffsetIsTheShelfsForOneToFortyRows() {
        for (rows in 1..40) for (selected in 0 until rows) {
            // controls::scroll_offset
            val rust = minOf(maxOf(selected - 2, 0), maxOf(rows - 6, 0))
            assertEquals("$selected of $rows", rust, SlotPageRules.scrollOffset(selected, rows))
            assertEquals("$selected of $rows", rust, PageCursor.at(list("s", rows).content(), selected).offset)
        }
    }

    @Test fun upAndDownGoRoundAndSkipLines() {
        session.open(SlotPage.menu("m", "M") {
            info("Server")
            action("One") {}
            busy("Working")
            action("Two", enabled = false) {}
            action("Three") {}
        })
        assertEquals("One", label())
        session.key(PageInput.DOWN)
        assertEquals("Three", label())
        session.key(PageInput.DOWN)
        assertEquals("One", label())
        session.key(PageInput.UP)
        assertEquals("Three", label())
    }

    @Test fun linesAboveTheFirstRowCanBeScrolledTo() {
        session.open(SlotPage.question("result", "DONE") {
            repeat(9) { info("Line $it") }
            action("OK") { close() }
        })
        assertEquals(PageCursor(9, 4), session.cursor)
        repeat(4) { session.key(PageInput.UP) }
        assertEquals(PageCursor(9, 0), session.cursor)
    }

    @Test fun aMenuKeepsItsRowAndAQuestionDoesNot() {
        session.open(list("menu", 4))
        session.key(PageInput.DOWN)
        session.close()
        session.open(list("menu", 4))
        assertEquals("Row 1", label())
        session.close()

        fun question() = SlotPage.question("q", "Q") {
            action("Keep") {}
            action("Upload") {}
        }
        session.open(question())
        session.key(PageInput.DOWN)
        session.close()
        session.open(question())
        assertEquals("Keep", label())
    }

    @Test fun theCursorNeverStartsOnADangerRow() {
        val page = SlotPage.menu("d", "D") {
            danger("Delete") {}
            action("Cancel") {}
        }
        assertEquals(listOf("d: the first row is a danger row"), page.content().faults())
        session.open(page)
        assertEquals("Cancel", label())
        session.key(PageInput.UP)
        assertEquals("Delete", label())
        session.close()
        session.open(page)
        assertEquals("Cancel", label())
    }

    @Test fun updateKeepsTheRowByKeyAndDoesNotLandOnDanger() {
        var first = false
        var gone = false
        session.open(SlotPage.menu("u", "U") {
            if (first) info("Status")
            action("Pause", key = "pause") {}
            if (!gone) action("Check") {}
            danger("Cancel All") {}
        })
        session.key(PageInput.DOWN)
        first = true
        session.update()
        assertEquals("Check", label())
        assertEquals(2, session.cursor!!.selected)
        gone = true
        session.update()
        assertEquals("Pause", label())
        assertEquals(1, surface.newPages)
    }

    @Test fun toggleAndChoiceChangeInPlace() {
        var on = false
        var mode = 0
        session.open(SlotPage.menu("v", "V") {
            toggle("Wi-Fi Only", { on }) { on = it }
            choice("Mode", listOf("Auto", "Demand", "Off"), { mode }) { mode = it }
        })
        session.key(PageInput.LEFT)
        assertTrue(on)
        assertEquals("On", surface.shown!!.rows[0].value)
        session.key(PageInput.A)
        assertEquals("Off", surface.shown!!.rows[0].value)
        session.key(PageInput.DOWN)
        session.key(PageInput.LEFT)
        assertEquals("Off", surface.shown!!.rows[1].value)
        session.key(PageInput.RIGHT)
        session.key(PageInput.A)
        assertEquals(1, mode)
    }

    @Test fun legendFollowsTheSelectedRow() {
        val page = SlotPage.menu("l", "L") {
            action("Go") {}
            toggle("On Off", { true }) {}
            help("why")
            legend(PageKey.START, "Refresh") {}
        }.content()
        val extra = listOf(LegendEntry("START", "Refresh"), LegendEntry("Y", "Help"))
        assertEquals(listOf(LegendEntry("A", "Select"), LegendEntry("B", "Back")) + extra, page.legend(page.rows[0]))
        assertEquals(listOf(LegendEntry("B", "Back"), LegendEntry("<>", "Change")) + extra, page.legend(page.rows[1]))
        assertEquals(listOf(LegendEntry("B", "Back")) + extra, page.legend(null))
    }

    @Test fun theSelectedRowsNoteWins() {
        val page = SlotPage.menu("n", "N") {
            note("page")
            action("A", note = "row") {}
            action("B") {}
        }.content()
        assertEquals("row", page.noteFor(page.rows[0]))
        assertEquals("page", page.noteFor(page.rows[1]))
        assertTrue(page.hasNote)
    }

    @Test fun noteIsAtMostTwoLinesOf48() {
        val fits = "Sync AUTOMATIC checks before a launch and uploads after an eject."
        assertTrue(SlotPage.menu("n", "N") { note(fits) }.content().faults().isEmpty())
        val long = fits + " " + fits
        assertEquals(1, SlotPage.menu("n", "N") { note(long) }.content().faults().size)
        assertEquals(1, SlotPage.menu("n", "N") { action("A label that is far too long to show") {} }
            .content().faults().size)
    }

    @Test fun subPagesGoBackOneLevelToTheRowThatOpenedThem() {
        fun child() = SlotPage.menu("child", "CHILD") { action("Inside") {} }
        val parent = SlotPage.menu("parent", "PARENT") {
            action("First") {}
            nav("Open") { open(child()) }
        }
        session.open(parent)
        session.key(PageInput.DOWN)
        session.key(PageInput.A)
        assertEquals("child", session.currentId)
        session.key(PageInput.B)
        assertEquals("parent", session.currentId)
        assertEquals("Open", label())
        assertEquals(0, backedOut)
        session.key(PageInput.B)
        assertEquals(1, backedOut)
        assertEquals(false, surface.open)
        assertNull(session.currentId)
    }

    @Test fun openingAPageAlreadyBelowReturnsToIt() {
        fun page(id: String) = SlotPage.menu(id, id) { action(id) {} }
        session.open(page("a"))
        session.open(page("b"))
        session.open(page("c"))
        session.open(page("a"))
        session.key(PageInput.B)
        assertEquals(1, backedOut)
    }

    @Test fun closeAndALateDismissAreNotBackingOut() {
        session.open(list("x", 1))
        session.close()
        session.dismissed()
        assertEquals(0, backedOut)
        session.open(list("x", 1))
        session.dismissed()
        session.dismissed()
        assertEquals(1, backedOut)
    }

    @Test fun onBackReplacesGoingBackAndBusyIgnoresKeys() {
        var asked = 0
        session.open(SlotPage.question("o", "O") {
            action("Go") {}
            onBack { asked++ }
        })
        session.key(PageInput.B)
        assertEquals(1, asked)
        assertTrue(surface.open)
        session.busy = true
        session.key(PageInput.B)
        session.tap(0)
        assertEquals(1, asked)
    }

    @Test fun helpIsAPageOfItsOwn() {
        session.open(SlotPage.menu("h", "H") {
            action("Go") {}
            help("The long story.")
        })
        session.key(PageInput.Y)
        assertEquals("The long story.", session.content!!.body)
        assertTrue(session.content!!.rows.isEmpty())
        session.key(PageInput.B)
        assertEquals("h", session.currentId)
    }

    @Test fun aTextRowPromptsAndShowsTheAnswer() {
        var user = ""
        session.open(SlotPage.menu("t", "T") { text("User", { user }) { user = it } })
        session.key(PageInput.A)
        surface.prompted!!.invoke("sam")
        assertEquals("sam", user)
        assertEquals("sam", surface.shown!!.rows[0].value)
    }

    @Test fun aPageThatCannotBeBuiltBacksOut() {
        session.open(SlotPage.menu("bad", "BAD") { error("no") })
        assertEquals(1, backedOut)
        assertEquals(false, session.isShowing)
    }

    @Test fun rowsAreCentredAsTheShelfsAndLeaveRoomForTheNote() {
        assertEquals(162, SlotPageRules.rowsTop(3, false))
        assertEquals(84, SlotPageRules.rowsTop(6, false))
        assertEquals(84, SlotPageRules.rowsTop(40, false))
        assertEquals(112, SlotPageRules.rowsTop(6, true))
        assertEquals(188, SlotPageRules.rowsTop(2, true))
        // Six rows under a note still end above the legend at 427.
        assertTrue(SlotPageRules.rowsTop(6, true) + 6 * SlotSkin.ROW_PITCH <= 427)
    }

    @Test fun aSecondPressNeverAnswersThePageTheFirstOpened() {
        val done = ArrayList<String>()
        session.open(SlotPage.menu("m", "M") {
            action("Open") {
                open(SlotPage.question("q", "Q") { action("Yes") { done.add("yes") } })
            }
        })
        surface.clock = 1000
        session.key(PageInput.A, 1000)
        session.key(PageInput.A, 1000 + SlotPageSession.QUIET_MS - 1)
        session.tap(0, at = 1000 + SlotPageSession.QUIET_MS - 1)
        assertTrue(done.isEmpty())
        session.key(PageInput.A, 1000 + SlotPageSession.QUIET_MS)
        assertEquals(listOf("yes"), done)
        session.key(PageInput.B, 0)
        assertEquals("m", session.currentId)
    }

    /** SlotAsk's pages: the A that started the game, pressed again, doesn't answer a question that just came up. */
    @Test fun aQuestionThatComesUpUnaskedWaitsLongerForAnAnswer() {
        assertEquals(600L, SlotPageSession.ASK_QUIET_MS)
        val done = ArrayList<String>()
        fun ask(): SlotPageSession {
            surface.clock = 1000
            return SlotPageSession(surface, SlotPageSession.ASK_QUIET_MS, { done.add("closed") }).also {
                it.open(SlotPage.question("q", "Q") {
                    action("Use Cloud") { done.add("cloud") }
                    action("Keep") { done.add("keep") }
                })
            }
        }
        val first = ask()
        first.key(PageInput.A, 1599)
        first.tap(0, at = 1599)
        assertTrue(done.isEmpty())
        first.key(PageInput.A, 1600)
        assertEquals(listOf("cloud"), done)
        done.clear()
        // An update of the page meanwhile doesn't shorten it.
        val updated = ask()
        surface.clock = 1100
        updated.update()
        updated.key(PageInput.DOWN, 1100) // the D-pad counts at once
        updated.key(PageInput.A, 1599)
        assertTrue(done.isEmpty())
        updated.key(PageInput.A, 1600)
        assertEquals(listOf("keep"), done)
        done.clear()
        ask().key(PageInput.B, 1001) // and so does B, the answer that changes nothing
        assertEquals(listOf("closed"), done)
    }

    @Test fun aRowThatTookTheCursorIsNotPressedByTheOldPress() {
        var running = false
        val done = ArrayList<String>()
        session.open(SlotPage.menu("s", "S") {
            action("Server") { done.add("server") }
            action(if (running) "Cancel Sync" else "Sync Now", key = "sync") { running = !running; done.add("sync") }
            action("Options") { done.add("options") }
        })
        session.key(PageInput.DOWN)
        surface.clock = 5000
        session.key(PageInput.A, 5000)
        session.key(PageInput.A, 5100)
        assertEquals(listOf("sync"), done)
        // A value stepped with A, or a row the player moved to, is not held back.
        session.key(PageInput.DOWN, 5100)
        session.key(PageInput.A, 5300)
        session.key(PageInput.A, 5310)
        assertEquals(listOf("sync", "options", "options"), done)
    }

    @Test fun aWorkerKnowsWhetherItsPageIsStillShowing() {
        fun copies() = SlotPage.menu("copies", "COPIES") { action("Back") {} }
        val old = copies()
        session.open(old)
        assertTrue(session.isCurrent(old))
        session.close()
        assertEquals(false, session.isCurrent(old))
        session.open(copies())
        assertEquals("copies", session.currentId)
        assertEquals(false, session.isCurrent(old))
    }

    @Test fun busyEndsWithItsPage() {
        session.open(list("a", 2))
        session.busy = true
        session.replace(list("b", 2))
        assertEquals(false, session.busy)
        session.open(list("c", 2))
        session.busy = true
        session.back()
        assertEquals("b", session.currentId)
        assertEquals(false, session.busy)
        session.close()
        session.busy = true
        assertEquals(false, session.busy)
    }

    @Test fun aReplacementThatCannotBeBuiltLeavesThePage() {
        session.open(list("a", 1))
        session.replace(SlotPage.menu("bad", "BAD") { error("no") })
        assertEquals("a", session.currentId)
        assertTrue(surface.open)
        assertEquals(0, backedOut)
    }

    @Test fun aBusyPageWhoseResultCannotBeBuiltCloses() {
        session.open(list("a", 1))
        session.open(SlotPage.question("work", "WORK") { busy("Working") })
        session.busy = true
        session.replace(SlotPage.menu("bad", "BAD") { error("no") })
        assertEquals(false, session.isShowing)
        assertEquals(false, surface.open)
        assertEquals(1, closed)
        assertEquals(1, backedOut)
        session.busy = false // the worker's finally
        session.open(list("a", 1))
        assertEquals(false, session.busy)
        session.key(PageInput.B)
        assertEquals(false, session.isShowing)
    }

    @Test fun aPageThatWasLoadingStartsAsIfItHadJustOpened() {
        session.open(list("l", 4))
        session.key(PageInput.DOWN)
        session.close()
        var loaded = false
        session.open(SlotPage.menu("l", "LIST") {
            if (loaded) repeat(4) { action("Row $it") {} } else busy("Reading")
        })
        assertEquals(null, label())
        loaded = true
        session.update()
        assertEquals("Row 1", label())
        session.close()

        loaded = false
        session.open(SlotPage.question("q", "Q") {
            start("Later")
            if (loaded) { action("Keep") {}; action("Later") {} } else busy("Reading")
        })
        loaded = true
        session.update()
        assertEquals("Later", label())
    }

    @Test fun closedRunsHoweverTheWindowGoes() {
        session.open(list("a", 1))
        session.close()
        assertEquals(1 to 0, closed to backedOut)
        session.open(list("a", 1))
        session.back()
        assertEquals(2 to 1, closed to backedOut)
        session.open(list("a", 1))
        session.dismissed()
        session.close()
        assertEquals(3 to 2, closed to backedOut)
        session.open(SlotPage.menu("bad", "BAD") { error("no") })
        assertEquals(4 to 3, closed to backedOut)
    }

    @Test fun aTapOnAListAFingerScrolledStaysWhereItIs() {
        session.open(list("t", 40))
        session.tap(33, top = 30)
        assertEquals(PageCursor(33, 30), session.cursor)
        session.tap(2)
        assertEquals(PageCursor(2, 2), session.cursor)
        session.tap(39, top = 60)
        assertEquals(PageCursor(39, 34), session.cursor)
    }

    @Test fun aFlowingPageLeavesScrollingToItsView() {
        session.open(SlotPage.question("f", "F") {
            repeat(9) { card(listOf("Card $it")) }
            action("OK") {}
            action("Cancel") {}
        })
        session.key(PageInput.UP)
        assertEquals("Cancel", label())
        assertTrue(session.content!!.flowing)
        assertEquals(false, list("u", 9).content().flowing)
    }

    @Test fun aProblemTakesTheNotesPlace() {
        var wrong: String? = null
        val page = SlotPage.menu("p", "P") {
            note("Use https:// only.")
            problem(wrong)
            action("Save", note = "row") {}
        }
        assertEquals("row", page.content().let { it.noteFor(it.rows[0]) })
        wrong = "Enter the user."
        assertEquals("Enter the user.", page.content().let { it.noteFor(it.rows[0]) })
    }

    @Test fun twoRowsWithOneKeyAreAFault() {
        val page = SlotPage.menu("k", "K") { repeat(2) { action("Same", value = "$it") {} } }
        assertEquals(listOf("k: two rows with the key Same"), page.content().faults())
    }

    @Test fun anAnswerIsDroppedWhenItsPageWentAwayUnderThePrompt() {
        var user = "old"
        session.open(SlotPage.menu("t", "T") { text("User", { user }) { user = it } })
        session.key(PageInput.A)
        session.close()
        surface.prompted!!.invoke("sam")
        assertEquals("old", user)
    }

    @Test fun oneAnswerCountsAndNoneAfterTheWait() {
        val first = OneAnswer<String?>("none")
        first.give(null)
        first.give("late")
        assertNull(first.await(1000))
        val nobody = OneAnswer("none")
        assertEquals("none", nobody.await(1))
        nobody.give("late")
        assertEquals("none", nobody.await(1))
        val interrupted = OneAnswer("none")
        Thread.currentThread().interrupt()
        assertEquals("none", interrupted.await(1000))
        assertTrue(Thread.interrupted())
    }
}
