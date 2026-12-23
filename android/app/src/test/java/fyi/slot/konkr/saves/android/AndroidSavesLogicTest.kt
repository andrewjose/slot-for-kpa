package fyi.slot.konkr.saves.android

import fyi.slot.konkr.saves.BackupId
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupOutcome
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.RestoreResult
import fyi.slot.konkr.saves.SaveStore
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafIdsTest {
    private val ext = SafIds.EXTERNAL_STORAGE

    @Test fun directIdOnInternalStorageAndSdCards() {
        assertEquals("primary:Saves/mGBA/Game.srm", SafIds.directId(ext, "primary:Saves", "mGBA/Game.srm"))
        assertEquals("1234-ABCD:saves/mGBA/G.srm", SafIds.directId(ext, "1234-ABCD:saves", "mGBA/G.srm"))
    }

    @Test fun volumeRootHasNoDoubleSeparator() {
        assertEquals("primary:mGBA/G.srm", SafIds.directId(ext, "primary:", "mGBA/G.srm"))
        assertEquals("primary:", SafIds.directId(ext, "primary:", ""))
    }

    @Test fun emptyPathIsTheRoot() {
        assertEquals("primary:Saves", SafIds.directId(ext, "primary:Saves", ""))
    }

    @Test fun otherProvidersAndVolumesAreListedNotAddressed() {
        assertNull(SafIds.directId("com.example.cloud", "primary:Saves", "a"))
        assertNull(SafIds.directId(null, "primary:Saves", "a"))
        assertNull(SafIds.directId(ext, "home:Saves", "a"))
        assertNull(SafIds.directId(ext, "raw:/storage/x", "a"))
    }

    @Test fun unsafeNamesAreNotAddressed() {
        assertNull(SafIds.directId(ext, "primary:Saves", "a/../b"))
        assertNull(SafIds.directId(ext, "primary:Saves", "a//b"))
        assertNull(SafIds.directId(ext, "primary:Saves", "a\\b"))
        assertNull(SafIds.directId(ext, "primary:Saves", "a\u0001b"))
        assertNull(SafIds.directId(ext, "primary:Sa/../ves", "a"))
    }

    @Test fun splitSeparatesTheLastSegment() {
        assertEquals("a/b" to "c", SafIds.split("a/b/c"))
        assertEquals("" to "c", SafIds.split("c"))
    }
}

class SaveMenuPayloadTest {
    @Test fun parsesRustsPayload() {
        val r = SaveMenuPayload.parse(
            """{"uri":"content://x/tree/primary%3AROMs/document/primary%3AROMs%2Fgba%2FG.gba","platform":"GBA","core":"mgba","file":"G.gba","playing":true}""",
        )!!
        assertEquals("GBA", r.platform)
        assertEquals("mgba", r.core)
        assertEquals("G.gba", r.file)
        assertTrue(r.playing)
        assertTrue(r.uri.startsWith("content://x/tree"))
    }

    @Test fun playingDefaultsToFalse() {
        assertFalse(SaveMenuPayload.parse("""{"uri":"u","core":"mgba"}""")!!.playing)
    }

    @Test fun missingUriCoreOrJsonIsNull() {
        assertNull(SaveMenuPayload.parse(null))
        assertNull(SaveMenuPayload.parse(""))
        assertNull(SaveMenuPayload.parse("not json"))
        assertNull(SaveMenuPayload.parse("""{"core":"mgba"}"""))
        assertNull(SaveMenuPayload.parse("""{"uri":"u"}"""))
    }
}

class LibraryCacheTest {
    private val games = JSONArray(
        """[
          {"uri":"content://a/1","filename":"Game One.gba","rom_ext":"gba","platform":"GBA"},
          {"uri":"content://a/2","filename":"Zipped.zip","rom_ext":"gb","platform":"GB"},
          {"uri":"content://a/3","filename":"Psp Game.iso","rom_ext":"iso","platform":"PSP"},
          {"uri":"content://a/4","filename":"Game One.gba","rom_ext":"gba","platform":"GBA"},
          {"uri":"content://a/5","filename":"Same Name.gbc","platform":"GBC"},
          {"uri":"","filename":"x.gba"},
          {"uri":"content://a/7","filename":""},
          {"uri":"content://a/8","filename":"..gba","rom_ext":"gba"},
          {"uri":"content://a/9","filename":"Other.sfc","rom_ext":"sfc","platform":"SNES"}
        ]""",
    )

    private fun parse(stemOf: (String, String, String, String) -> String = { _, _, _, stem -> stem }) = LibraryCache.parse(
        games,
        coreFolder = { _, ext -> if (ext == "iso") null else if (ext == "sfc") throw IllegalStateException("boom") else "mGBA" },
        saveStem = stemOf,
    )

    @Test fun keepsManagedGamesOnly() {
        val list = parse()
        assertEquals(listOf("content://a/1", "content://a/2", "content://a/4", "content://a/5"), list.map { it.uri })
    }

    @Test fun everyCopyIsParsedAndOneStandsForTheSave() {
        assertEquals(1, LibraryIndex(parse()).games.count { it.saveStem == "Game One" })
    }

    @Test fun romExtFallsBackToTheFileExtension() {
        assertEquals("gbc", parse().first { it.uri == "content://a/5" }.romExt)
    }

    @Test fun stemComesFromTheRegistry() {
        val list = parse { _, _, uri, stem -> if (uri.endsWith("/2")) "$stem [1a2b3c4d]" else stem }
        assertEquals("Zipped [1a2b3c4d]", list.first { it.uri == "content://a/2" }.saveStem)
        assertEquals("Zipped", list.first { it.uri == "content://a/2" }.romStem)
    }

    @Test fun aFailingRegistryKeepsThePlainStem() {
        val list = parse { _, _, _, _ -> throw IllegalStateException("boom") }
        assertEquals("Game One", list.first().saveStem)
    }

    @Test fun validStemRules() {
        assertTrue(LibraryCache.validStem("Game [1a2b3c4d]"))
        assertFalse(LibraryCache.validStem(""))
        assertFalse(LibraryCache.validStem(".."))
        assertFalse(LibraryCache.validStem("a/b"))
        assertFalse(LibraryCache.validStem("a\tb"))
        assertEquals("Long".padEnd(200, 'x'), LibraryCache.baseStem("Long".padEnd(300, 'x') + ".gba"))
        assertEquals("A B", LibraryCache.baseStem("  A B .gba"))
    }
}

class StateNamesTest {
    @Test fun matchesAutoManualAndNumberedStates() {
        assertTrue(StateNames.matches("Game", "Game.state"))
        assertTrue(StateNames.matches("Game", "Game.state.auto"))
        assertTrue(StateNames.matches("Game", "Game.state1"))
        assertTrue(StateNames.matches("Game", "Game.state9"))
    }

    @Test fun rejectsPicturesOtherGamesAndOddNames() {
        assertFalse(StateNames.matches("Game", "Game.state.auto.png"))
        assertFalse(StateNames.matches("Game", "Game.state10"))
        assertFalse(StateNames.matches("Game", "Game.state0"))
        assertFalse(StateNames.matches("Game", "Game 2.state"))
        assertFalse(StateNames.matches("Game", "Game.srm"))
        assertFalse(StateNames.matches("Game", "Game.states"))
    }
}

class DynamicSaveStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun followsTheCurrentStoreOnEveryCall() {
        val a = FileSaveStore(tmp.newFolder("a"))
        val b = FileSaveStore(tmp.newFolder("b"))
        var current: SaveStore = a
        val dynamic = DynamicSaveStore { current }
        assertTrue(dynamic.write("x/one.txt", "A".toByteArray()))
        assertTrue(a.exists("x/one.txt"))
        assertFalse(b.exists("x/one.txt"))
        current = b
        assertNull(dynamic.read("x/one.txt"))
        assertTrue(dynamic.write("x/one.txt", "B".toByteArray(), createOnly = true))
        assertFalse(dynamic.write("x/one.txt", "C".toByteArray(), createOnly = true))
        assertEquals("B", String(b.read("x/one.txt")!!))
        assertNotNull(dynamic.stat("x/one.txt"))
        assertEquals(listOf("one.txt"), dynamic.list("x").map { it.name })
        assertTrue(dynamic.mkdirs("y/z"))
    }

    @Test fun deleteStaysInsideBackups() {
        val a = FileSaveStore(tmp.newFolder("a"))
        val dynamic = DynamicSaveStore { a }
        dynamic.write("_backups/mGBA/G/1/G.srm", "S".toByteArray())
        dynamic.write("mGBA/G.srm", "S".toByteArray())
        assertTrue(dynamic.deleteTree("_backups/mGBA/G/1"))
        try {
            dynamic.deleteTree("mGBA/G.srm")
            throw AssertionError("deleteTree outside _backups must be refused")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertTrue(dynamic.exists("mGBA/G.srm"))
    }
}

class SaveUiTextTest {
    private fun info(label: String, reason: BackupReason = BackupReason.MANUAL) =
        BackupInfo(BackupId("mGBA", "G", "20261213-101500-manual"), reason, label, 0L, emptyList())

    @Test fun exportToastCounts() {
        assertEquals(Notice(NoticeKind.NOTICE, "No saves were found to export"), Notice.parse(SaveUiText.exportNotice(0, 0, 0)))
        assertEquals(Notice(NoticeKind.NOTICE, "Exported 1 save", kept = true), Notice.parse(SaveUiText.exportNotice(1, 0, 0)))
        assertEquals(
            Notice(NoticeKind.NOTICE, "Exported 3 saves and 2 states", "See the Debug Log for 1 note", kept = true),
            Notice.parse(SaveUiText.exportNotice(3, 2, 1)),
        )
        assertEquals(
            Notice(NoticeKind.NOTICE, "Exported 0 saves and 2 states", "See the Debug Log for 2 notes", kept = true),
            Notice.parse(SaveUiText.exportNotice(0, 2, 2)),
        )
    }

    @Test fun ejectFirstAndFailuresAreProblems() {
        assertEquals(Notice(NoticeKind.PROBLEM, "Eject the game first"), Notice.parse(SaveUiText.EJECT_FIRST))
        assertEquals(
            Notice(NoticeKind.PROBLEM, "Couldn't read the zip again", "Nothing was changed"),
            Notice.parse(SaveUiText.notice(NoticeKind.PROBLEM, "Couldn't read the zip again", "Nothing was changed")),
        )
    }

    /** The two-line texts of TOASTS.md section 6, each with its kind named (review finding 4). */
    @Test fun saveBackupsNotices() {
        fun problem(title: String, hint: String = "") = Notice(NoticeKind.PROBLEM, title, hint)
        fun news(title: String, hint: String = "") = Notice(NoticeKind.NOTICE, title, hint, kept = true)
        val made = BackupOutcome.Created(BackupId("mGBA", "G", "b"))
        val long = "could not reach https://u:pw@nas.lan/dav " + "because of a very long story ".repeat(4)
        for ((wire, want) in listOf(
            SaveUiText.BLOCKED_RESTORE to problem("Eject the game first", "Then Select, Y on the shelf"),
            SaveUiText.NO_SAVES_KEPT to problem("No saves kept for this game"),
            SaveUiText.BACKUP_EMPTY to problem("This backup has no save file"),
            SaveUiText.RENAME_FAILED to problem("Couldn't rename that backup"),
            SaveUiText.DELETE_FAILED to problem("Couldn't delete that backup"),
            SaveUiText.backedUp(made, playing = false) to news("Backup saved"),
            SaveUiText.backedUp(made, playing = true) to news("Backup saved", "From the last in-game save"),
            SaveUiText.backedUp(BackupOutcome.NothingToBackUp, false) to Notice(NoticeKind.NOTICE, "No save to back up yet"),
            SaveUiText.backedUp(BackupOutcome.Failed("disk full"), false) to problem("Couldn't back up", "disk full"),
            SaveUiText.restored(RestoreResult.Done(emptyList())) to news("Backup restored", "The game uses it from the next start"),
            SaveUiText.restored(RestoreResult.Done(emptyList(), "no marker")) to problem("Backup restored", "no marker"),
            SaveUiText.restored(RestoreResult.Failed("disk full")) to problem("Couldn't restore", "disk full"),
            SaveUiText.restored(RestoreResult.Failed("disk full", partial = true)) to
                problem("Only part of it was restored", "The earlier save is in the backups"),
            SaveUiText.restoredAtLaunch("Zelda") to news("Save restored for Zelda"),
            SaveUiText.launchRestoreFailed("disk full") to problem("Couldn't restore a save", "disk full"),
        )) assertEquals(want, Notice.parse(wire))
        for (wire in listOf(SaveUiText.backedUp(BackupOutcome.Failed(long), false), SaveUiText.launchRestoreFailed(long),
            SaveUiText.restored(RestoreResult.Failed(long)), SaveUiText.restoredAtLaunch(long))) {
            val n = Notice.parse(wire)
            assertTrue(wire, n.title.length <= 48 && n.hint.length <= 48)
            assertFalse(wire, "nas.lan" in n.hint)
        }
    }

    @Test fun saveNoticeLinesFitFortyEightCharacters() {
        val samples = listOf(
            SaveUiText.exportNotice(3, 2, 1000),
            SaveUiText.EJECT_FIRST,
            SaveUiText.looseNoneNotice(0),
            SaveUiText.notice(NoticeKind.PROBLEM, "Something went wrong", "No save was deleted. See the Debug Log"),
            SaveUiText.notice(NoticeKind.PROBLEM, "Couldn't create the \"Saves\" folder"),
        )
        for (wire in samples) {
            val n = Notice.parse(wire)
            assertTrue(n.title, n.title.length <= 48)
            assertTrue(n.hint, n.hint.length <= 48)
        }
    }

    @Test fun importToastCounts() {
        assertEquals("Nothing was imported.", SaveUiText.importDone(0, 0, 0, 0))
        assertEquals("Imported 3 save files for 2 games.", SaveUiText.importDone(3, 2, 0, 0))
        val text = SaveUiText.importDone(1, 1, 2, 1)
        assertTrue(text.contains("2 games skipped"))
        assertTrue(text.contains("1 failed"))
    }

    @Test fun pagingCoversEveryRowOnce() {
        val rows = (1..7).toList()
        assertEquals(3, SaveUiText.pageCount(rows.size, 3))
        assertEquals(1, SaveUiText.pageCount(0, 3))
        assertEquals(listOf(1, 2, 3), SaveUiText.page(rows, 0, 3))
        assertEquals(listOf(7), SaveUiText.page(rows, 2, 3))
        assertEquals(emptyList<Int>(), SaveUiText.page(rows, 3, 3))
    }

    @Test fun backupRowShowsTimeReasonAndLabel() {
        assertEquals("2026-12-13 10:15 - manual", SaveUiText.backupRow(info(""), "2026-12-13 10:15"))
        assertEquals(
            "2026-12-13 10:15 - import - before boss",
            SaveUiText.backupRow(info("before boss", BackupReason.IMPORT), "2026-12-13 10:15"),
        )
    }

    @Test fun sizes() {
        assertEquals("512 B", SaveUiText.sizeText(512))
        assertEquals("32 KiB", SaveUiText.sizeText(32 * 1024))
        assertEquals("1.5 MiB", SaveUiText.sizeText(1536 * 1024))
    }

    @Test fun looseImportTexts() {
        assertEquals(
            Notice(NoticeKind.NOTICE, "No saves found beside your games"),
            Notice.parse(SaveUiText.looseNoneNotice(0)),
        )
        // With reasons it is still the page's text (not yet a notice): unchanged.
        assertEquals("No saves beside your games could be matched: 1 name fits several games.", SaveUiText.looseNoneNotice(1))
        assertEquals("No saves were found beside your games.", SaveUiText.looseNoneFound(0))
        assertEquals("No saves beside your games could be matched: 1 name fits several games.", SaveUiText.looseNoneFound(1))
        assertEquals("No saves beside your games could be matched: 2 names fit several games.", SaveUiText.looseNoneFound(2))
        assertEquals("1 save file found beside your games: ", SaveUiText.loosePrefix(1, 0))
        assertEquals(
            "3 save files found beside your games (2 more fit several games and are left out): ",
            SaveUiText.loosePrefix(3, 2),
        )
    }

    @Test fun siblingSummary() {
        assertTrue(SaveUiText.siblingSummary(0, 0, 0, 0, true).startsWith("No saves were found"))
        assertEquals(
            "4 to copy, 2 already there, 1 kept (newer in the folder). Nothing is moved or deleted.",
            SaveUiText.siblingSummary(4, 2, 1, 0, false),
        )
        assertEquals(
            "1 to copy, 1 beside the ROMs left alone (slot.'s own save differs and is used). Nothing is moved or deleted.",
            SaveUiText.siblingSummary(1, 0, 0, 0, false, slotWins = 1),
        )
    }
}
