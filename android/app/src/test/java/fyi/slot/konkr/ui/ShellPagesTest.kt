package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ShellPagesTest {
    private class Surface : PageSurface {
        var shown: PageContent? = null
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {
            shown = content
        }
        override fun dismiss() {}
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {}
    }

    private var closed = 0
    private val session = SlotPageSession(Surface(), { closed++ })

    @Before fun forget() = SlotPageMemory.clear()

    private fun labels(page: SlotPage) = page.content().rows.map { it.label }
    private fun selected() = session.cursor!!.row(session.content!!)?.label

    /** Presses A on the row called [label]. */
    private fun press(label: String) = session.tap(session.content!!.rows.indexOfFirst { it.label == label })

    private fun assertDialog(page: SlotPage, title: String, message: String, vararg rows: String) {
        val content = page.content()
        assertTrue(content.question)
        assertEquals(title, content.title)
        assertEquals(message, content.body)
        assertEquals(rows.toList(), content.rows.map { it.label })
        assertTrue(content.rows.all { it.kind == RowKind.ACTION })
        assertTrue(content.faults().toString(), content.faults().isEmpty())
        session.open(page)
        assertEquals(rows.first(), selected())
        session.close()
    }

    // The launch questions and the transfer question: titles, words and order of the dialogs they replaced.

    @Test fun sharedSaveConflict() = assertDialog(ShellPages.sharedSaveConflict({}, {}, {}), "SAVE CONFLICT",
        "mGBA and gpSP have different saves for this game. Choose which one to keep. Both are backed up.",
        "CANCEL", "KEEP mGBA SAVE", "KEEP gpSP SAVE")

    @Test fun coreSaveConflict() = assertDialog(ShellPages.coreSaveConflict("Gambatte", "mGBA", {}, {}, {}),
        "SAVE CONFLICT",
        "Gambatte and mGBA both have newer saves for this game. Choose which one to keep. The other is backed up.",
        "CANCEL", "KEEP GAMBATTE SAVE", "KEEP MGBA SAVE")

    @Test fun folderSaveChanged() = assertDialog(ShellPages.folderSaveChanged({}, {}), "SAVE FOLDER",
        "Your save folder has a different game save from where you left off in slot.",
        "USE THE FOLDER'S SAVE", "RESUME WHERE YOU LEFT OFF")

    @Test fun coreState() = assertDialog(ShellPages.coreState("mGBA", {}, {}, {}), "SAVE STATE",
        "The mGBA save state may be older than your in-game save. Choose which one to load.",
        "CANCEL", "IN-GAME SAVE", "mGBA SAVE STATE")

    @Test fun transferConflict() {
        assertDialog(ShellPages.transferConflict(false, 1, {}, {}), "SAVES ALREADY IN THIS FOLDER",
            "1 game has different saves in this folder than in slot. Which should the folder keep? " +
                "The other copy is kept beside it.",
            "KEEP SLOT. SAVES", "KEEP FOLDER SAVES")
        assertDialog(ShellPages.transferConflict(true, 3, {}, {}), "STATES ALREADY IN THIS FOLDER",
            "3 games have different states in this folder than in slot. Which should the folder keep? " +
                "The other copy is kept beside it.",
            "KEEP SLOT. STATES", "KEEP FOLDER STATES")
    }

    @Test fun eachAnswerIsItsOwnRow() {
        var got = ""
        val page = ShellPages.sharedSaveConflict({ got = "cancel" }, { got = "mgba" }, { got = "gpsp" })
        for ((label, answer) in listOf("CANCEL" to "cancel", "KEEP mGBA SAVE" to "mgba", "KEEP gpSP SAVE" to "gpsp")) {
            session.open(page)
            press(label)
            assertEquals(answer, got)
            session.close()
        }
    }

    @Test fun linkShareAnswersThenCloses() {
        val answers = ArrayList<Int>()
        for (label in listOf("CANCEL", "ALLOW ONCE", "ALWAYS ALLOW")) {
            session.open(ShellPages.linkShare("PEER") { answers.add(it) })
            assertEquals("CANCEL", selected())
            press(label)
        }
        assertEquals(listOf(0, 1, 2), answers)
        assertEquals(3, closed)
    }

    @Test fun theSafeRowIsFirstAndSelected() {
        val pages = listOf(
            ShellPages.redoLabels(2, {}) to listOf("CANCEL", "KEEP MY PICKS", "REDO EVERYTHING"),
            ShellPages.raSignOut("Sign out?", { null }, {}) to listOf("STAY SIGNED IN", "SIGN OUT"),
            ShellPages.removeRomFolder(listOf("a" to "Roms", "b" to "Roms")) {} to listOf("CANCEL", "ROMS", "ROMS"),
        )
        for ((page, rows) in pages) {
            assertEquals(rows, labels(page))
            assertTrue(page.content().faults().toString(), page.content().faults().isEmpty())
            session.open(page)
            assertEquals(rows.first(), selected())
            session.close()
        }
    }

    /** Andrew's choice of 2026-12-15, the one exception to "safe row first". */
    @Test fun resetIsFirstAndSelectedThenExportThenCancel() {
        val did = ArrayList<String>()
        val page = ShellPages.reset({ did.add("reset") }, { did.add("export") })
        assertEquals(listOf("RESET", "EXPORT SAVES FIRST", "CANCEL"), labels(page))
        assertTrue(page.content().faults().toString(), page.content().faults().isEmpty())
        session.open(page)
        assertEquals("RESET", selected())
        session.key(PageInput.A)
        assertEquals(listOf("reset"), did)
        // The window is gone before the export opens its own.
        press("EXPORT SAVES FIRST")
        assertEquals(1, closed)
        assertEquals(listOf("reset", "export"), did)
        // Exporting comes back to a fresh question: RESET again, whatever row was used last.
        session.open(page)
        assertEquals("RESET", selected())
        press("CANCEL")
        assertEquals(listOf("reset", "export"), did)
    }

    @Test fun removingAFolderGivesItsUri() {
        var removed = ""
        session.open(ShellPages.removeRomFolder(listOf("content://a" to "Roms", "content://b" to "More")) {
            removed = it
        })
        press("MORE")
        assertEquals("content://b", removed)
        assertEquals(1, closed)
    }

    @Test fun romFolderFollowsTheStateAndStaysUpForAPicker() {
        var state = RomFolderState(listOf("ROMs"), hasAll = true, more = false, own = emptyList())
        var picked = 0
        session.open(ShellPages.romFolders({ state }, { picked++ }, {}, {}, {}))
        assertEquals(listOf("ALL SYSTEMS", "ADD ANOTHER FOLDER", "ONE SYSTEM"), session.content!!.rows.map { it.label })
        assertEquals("All systems: ROMs\nOwn folder: none", session.content!!.body)
        press("ALL SYSTEMS")
        assertEquals(1, picked)
        assertEquals(0, closed)
        state = RomFolderState(listOf("ROMs", "SD/more"), hasAll = true, more = true, own = listOf("GBA"))
        session.update()
        assertEquals(listOf("CHANGE FIRST FOLDER", "ADD ANOTHER FOLDER", "REMOVE A FOLDER", "ONE SYSTEM"),
            session.content!!.rows.map { it.label })
        assertEquals("CHANGE FIRST FOLDER", selected())
    }

    @Test fun saveFolderRows() {
        fun page(states: Boolean) = ShellPages.saveFolder(states, { "" }, {}, {}, {}, {})
        assertEquals(listOf("ALL SYSTEMS", "ONE SYSTEM", "WITH THE ROMS", "NEXT TO MY GAMES"), labels(page(false)))
        assertEquals(listOf("ALL SYSTEMS", "ONE SYSTEM", "WITH THE ROMS"), labels(page(true)))
        assertEquals("All systems: with the ROMs\nOwn folder: GBA, SNES",
            ShellText.saveFolderSummary(true, "with the ROMs", listOf("GBA", "SNES")))
    }

    @Test fun copiedShowsOnlyWhatHappened() {
        val plain = ShellPages.copied(false, CopyCounts(1, 0, 0, 0)).content()
        assertEquals(listOf("Copied" to "1 file", "OK" to null), plain.rows.map { it.label to it.value })
        assertNull(plain.body)
        val all = ShellPages.copied(true, CopyCounts(4, 1, 2, 3)).content()
        assertEquals("STATES COPIED", all.title)
        assertEquals(listOf("Copied", "Old copies kept", "Folder's states kept", "Couldn't copy", "OK"),
            all.rows.map { it.label })
        assertTrue(all.faults().toString(), all.faults().isEmpty())
    }

    @Test fun newPagesStartOnBack() {
        val pages = Emulator.values().map { ShellPages.missingEmulator(it) {} } + listOf(
            ShellPages.gameFailed("rom", {}, {}, {}), ShellPages.gameFailed("saves", {}, {}, {}),
            ShellPages.gameFailed("core", {}, {}, {}), ShellPages.coreFailed("FCEUmm", true) {},
            ShellPages.coreFailed("mGBA", false) {})
        for (page in pages) {
            assertTrue(page.content().faults().toString(), page.content().faults().isEmpty())
            session.open(page)
            assertEquals(page.title, "BACK", selected())
            session.close()
        }
        assertEquals("YABASANSHIRO 2 NEEDED", ShellPages.missingEmulator(Emulator.YABASANSHIRO) {}.title)
    }

    @Test fun failedLaunchRowsFixTheCause() {
        assertEquals(listOf("REFRESH LIBRARY", "CHOOSE ROM FOLDER", "BACK"),
            labels(ShellPages.gameFailed("rom", {}, {}, {})))
        assertEquals(listOf("CHOOSE SAVE FOLDER", "BACK"), labels(ShellPages.gameFailed("saves", {}, {}, {})))
        assertEquals(listOf("BIOS FOLDER", "BACK"), labels(ShellPages.coreFailed("FCEUmm", true) {}))
        assertEquals(listOf("BACK"), labels(ShellPages.coreFailed("mGBA", false) {}))
        assertEquals("Controls couldn't be read in full. A copy was kept.",
            ShellPages.settingsRepaired("Controls").content().body)
    }

    @Test fun signInNeverShowsThePassword() {
        val form = RaSignInForm()
        val page = ShellPages.raSignIn(form) {}
        assertEquals(listOf("USERNAME", "PASSWORD", "SIGN IN", "CANCEL"), labels(page))
        form.password = "hunter2"
        assertTrue(!page.toJson().contains("hunter2"))
        form.signing = true
        assertEquals("Signing in…", page.content().rows.first().label)
    }

    @Test fun previousVersions() {
        val picked = ArrayList<String>()
        val page = ShellPages.versions("You have 3.1.0.", listOf(VersionRow("0", "3.0.9  (latest)", "2026-12-01")),
            { picked.add(it) }, {})
        assertEquals(listOf("3.0.9  (latest)", "REFRESH LIST", "BACK"), labels(page))
        session.open(ShellPages.versionsLoading())
        session.replace(page)
        press("3.0.9  (latest)")
        assertEquals(listOf("0"), picked)
    }
}
