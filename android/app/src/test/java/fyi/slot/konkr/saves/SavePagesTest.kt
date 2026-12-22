package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.android.SaveUiText
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageCursor
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.RowKind
import fyi.slot.konkr.ui.SlotPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SavePagesTest {
    private val done = ArrayList<String>()

    private val nav = object : PageNav {
        override fun open(page: SlotPage) {}
        override fun replace(page: SlotPage) {}
        override fun back() { done.add("back") }
        override fun close() { done.add("close") }
        override fun update() {}
        override var busy = false
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) =
            onDone("typed over $initial")
        override fun isCurrent(page: SlotPage) = true
    }

    private fun labels(c: PageContent) = c.rows.map { it.label }
    private fun selected(c: PageContent) = c.rows[PageCursor.first(c).selected].label
    private fun press(page: SlotPage, label: String) = page.content().rows.first { it.label == label }.press(nav)
    private fun info(label: String = "", path: String = "20261213-101500-manual") =
        BackupInfo(BackupId("mGBA", "G", path), BackupReason.MANUAL, label, 0L, emptyList())
    private val game = LibraryGame("content://g", "G.gba", "gba", "GBA", "mGBA", "G")

    @Test fun export() {
        var states = false
        val page = SavePages.export({ states }, { states = it }) { done.add("choose") }
        val content = page.content()
        assertEquals("EXPORT SAVES", content.title)
        assertEquals(listOf("CHOOSE WHERE TO SAVE", "INCLUDE STATES", "CANCEL"), labels(content))
        assertEquals("Off", content.rows[1].value)
        press(page, "INCLUDE STATES")
        assertEquals("On", page.content().rows[1].value)
        assertEquals("CHOOSE WHERE TO SAVE", selected(content))
        assertTrue(content.faults().isEmpty())
    }

    @Test fun importPlanNeverStartsOnARowThatOverwrites() {
        val applied = ArrayList<ConflictPolicy>()
        val replacing = SavePages.importPlan("IMPORT SAVES", "m", writable = true, replaces = true) { applied.add(it) }.content()
        assertEquals(listOf("OVERWRITE OLDER ONLY", "SKIP EXISTING", "OVERWRITE ALL", "CANCEL"), labels(replacing))
        assertEquals("SKIP EXISTING", selected(replacing))
        assertEquals(RowKind.DANGER, replacing.rows[2].kind)
        replacing.rows.forEach { it.press(nav) }
        assertEquals(listOf(ConflictPolicy.OVERWRITE_OLDER, ConflictPolicy.SKIP, ConflictPolicy.OVERWRITE_ALL), applied)
        val adding = SavePages.importPlan("IMPORT SAVES", "m", writable = true, replaces = false) {}.content()
        assertEquals("OVERWRITE OLDER ONLY", selected(adding))
        val nothing = SavePages.importPlan("IMPORT SAVES", "m", writable = false, replaces = false) {}.content()
        assertEquals(listOf("CLOSE"), labels(nothing))
    }

    @Test fun restoreAndDeleteStartOnCancel() {
        for ((page, word) in listOf(
            SavePages.confirmRestore("G") { done.add("restore") } to "RESTORE",
            SavePages.confirmDelete("G") { done.add("delete") } to "DELETE",
        )) {
            val content = page.content()
            assertEquals(listOf("CANCEL", word), labels(content))
            assertEquals("CANCEL", selected(content))
            assertEquals(RowKind.DANGER, content.rows[1].kind)
            assertTrue(content.question)
            assertTrue(content.faults().isEmpty())
        }
    }

    @Test fun backupsMenu() {
        val state = SavePages.BackupsHome(game, playing = false, backups = 2, inSaveFolder = true, autosaves = 1,
            hand = true, backUpOnExit = false, pause = "CLOUD SYNC: ON")
        val page = SavePages.backups(state, { done.add("now") }, { done.add("list") }, { done.add("cloud") },
            { state.backUpOnExit = !state.backUpOnExit }, { state.pause = "CLOUD SYNC: PAUSED" })
        val content = page.content()
        assertEquals(listOf("BACK UP NOW", "BACKUPS", "CLOUD AND AUTOSAVES...", "BACK UP ON EXIT", "CLOUD SYNC", "CLOSE"),
            labels(content))
        assertEquals("Saves for G (mGBA). 2 backups.", content.body)
        assertEquals("ON", content.rows[4].value)
        assertEquals(CloudUiText.pauseNote(paused = false), page.content().rows[4].note)
        press(page, "CLOUD SYNC")
        assertEquals(CloudUiText.pauseNote(paused = true), page.content().rows[4].note)
        press(page, "BACK UP ON EXIT")
        assertEquals("PAUSED", page.content().rows[4].value)
        assertEquals("On", page.content().rows[3].value)
        assertEquals("cloud-sync", page.content().rows[4].key)
        val bare = SavePages.BackupsHome(game, true, 0, false, 0, false, false, null)
        val small = SavePages.backups(bare, {}, {}, {}, {}, {}).content()
        assertEquals(listOf("BACK UP NOW", "BACK UP ON EXIT", "CLOSE"), labels(small))
        assertTrue(small.body!!.contains("as last saved") && small.body!!.contains("uninstalled"))
    }

    @Test fun backupListPagesAsBefore() {
        val list = (1..4).map { info(if (it == 1) "before boss" else "", "b$it") }
        val first = SavePages.backupList("G", list, 0, { "2026-12-13 10:15" }, { done.add(it.id.path) }, {}).content()
        assertEquals(5, first.rows.size)
        assertEquals("manual - before boss", first.rows[0].value)
        assertEquals("NEXT PAGE", first.rows[3].label)
        assertEquals("G: page 1 of 2. Newest first.", first.note)
        assertTrue(first.faults().isEmpty())
        val last = SavePages.backupList("G", list, 1, { "t" }, {}, {}).content()
        assertEquals(listOf("t", "BACK"), labels(last))
    }

    @Test fun backupAndRename() {
        val entry = SavePages.backup(info(), "t", {}, {}, {}).content()
        assertEquals(listOf("RESTORE", "RENAME", "DELETE", "BACK"), labels(entry))
        assertEquals("RESTORE", selected(entry))
        var name = "old"
        val page = SavePages.rename({ name }, { name = it }) { done.add("save $name") }
        press(page, "NAME")
        press(page, "SAVE NAME")
        assertEquals(listOf("save typed over old"), done)
    }

    @Test fun cleanUpChoiceStartsOnBack() {
        val item = SaveNameCleanup.Item(game, SaveNameCleanup.Fix("GBA", "u", "G", "G [1]", "G", emptyList()), emptyList(), true)
        val content = SavePages.cleanUpChoice(item, { "t" }) {}.content()
        assertEquals(listOf("USE THE CODE-NAME COPY", "KEEP THE PLAIN COPY", "KEEP BOTH", "BACK"), labels(content))
        assertEquals("BACK", selected(content))
        val home = SavePages.cleanUp(SaveNameCleanup.Preview(listOf(item)), 6, {}, {}).content()
        assertEquals(listOf("G", "CANCEL"), labels(home))
        assertEquals("CHOOSE", home.rows[0].value)
    }

    @Test fun savesFolderStartsOnCancelWhenAFileWouldBeReplaced() {
        assertEquals("CANCEL", selected(SavePages.siblingConfirm("m", empty = false, replaces = true) {}.content()))
        assertEquals("USE IT AND COPY", selected(SavePages.siblingConfirm("m", false, false) {}.content()))
        assertEquals("USE THIS FOLDER", selected(SavePages.siblingConfirm("m", true, false) {}.content()))
    }

    @Test fun launchQuestionKeepsItsRows() {
        val content = SavePages.noSaveFound("G", "the mirror", {}, {}).content()
        assertEquals("No save found for G. Use the copy from the mirror?", content.body)
        assertEquals(listOf("USE IT", "START WITHOUT"), labels(content))
        assertEquals("USE IT", selected(content))
    }

    @Test fun resultRows() {
        assertTrue(SaveUiText.importRows(0, 0, 0, 0, 0).isEmpty())
        assertEquals(listOf("Imported" to "1 file, 1 game", "Skipped" to "2 games", "Failed part-way" to "1 game"),
            SaveUiText.importRows(1, 1, 2, 1, 0))
        assertEquals("", SaveUiText.importWhy(0, 0, 0))
        val report = SiblingReport(0, 0, 0, 0, 0, 0, 0, 0)
        assertTrue(SaveUiText.siblingRows(report).isEmpty())
        assertEquals("No saves found next to the ROMs to copy.", SaveUiText.siblingNote(report))
        val copied = report.copy(copied = 2, slotCopyWon = 1)
        assertEquals(listOf("Copied" to "2", "Left beside the ROMs" to "1"), SaveUiText.siblingRows(copied))
        val page = SavePages.result("r", "DONE", "n", SaveUiText.siblingRows(copied)).content()
        assertEquals("OK", selected(page))
        assertTrue(page.faults().isEmpty())
    }
}
