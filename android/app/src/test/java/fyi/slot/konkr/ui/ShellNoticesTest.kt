package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellNoticesTest {
    private val n = ShellNotices
    private val name = "A very long folder name that would never fit on one line of a notice"

    private val problems = listOf(
        n.oldSaveNames(1), n.oldSaveNames(99999),
        n.starNotSaved(), n.appNotOpened(), n.noHomeChooser(), n.raNotOpened(), n.appsNotOpened(), n.storeNotOpened(),
        n.saveCopyFailed(), n.saveFolderUnreadable(), n.romFolderReadOnly(), n.ejectFirst(),
        n.settingNotSaved(), n.settingsBackupFailed(), n.downloadFailed(name), n.folderAlreadyInLibrary(),
        n.noFolderAccess(), n.noFolderPicker(), n.noFilePicker(), n.noRomFolder(), n.folderAccessExpired(name),
        n.libraryTooBig(1), n.libraryTooBig(99999), n.someGamesSkipped(), n.biosFailed(), n.noDebugLog(),
        n.screenshot(false), n.wallpaperNotRemoved(), n.fileNotImported(null),
        n.fileNotImported("Wallpaper must be a PNG up to 4096 × 4096."), n.labelsNotRedone(),
        n.labelNeedsInternet(), n.labelRescrapeFailed(), n.noPictures(), n.selectGameFirst(),
        n.labelNotRemoved(), n.labelNotImported(null),
        n.labelNotImported("Labels must be a PNG up to 2048 × 2048."),
    )
    private val flashes = listOf(
        n.alreadyHome(), n.noLightGun(), n.noMouse(), n.gamesReady(1), n.gamesReady(99999),
        n.libraryUpToDate(), n.screenshot(true), n.wallpaperUpdated(), n.labelRemoved(), n.labelUpdated(),
    )
    private val news = listOf(
        n.codeCopied(), n.otherCoreCopyLater(), n.otherSaveKept("SD card"), n.otherSaveKept(name), n.olderSavesKept(1), n.olderSavesKept(99999), n.savesWithRoms(true), n.savesWithRoms(false),
        n.usesAllSystems("Famicom Disk System"), n.usesAllSystems(name), n.savesAlreadyCopied("save"),
        n.savesAlreadyCopied("state"), n.shareCoreSaves(true), n.shareCoreSaves(false),
        n.resetBackups(0), n.resetBackups(1), n.resetBackups(99999), n.folderRemoved(name),
        n.folderGivesSystem("Famicom Disk System"), n.folderAdded(name), n.biosReady(), n.logSaved(name),
        n.redoingLabels(1, 0), n.redoingLabels(99999, 99999), n.labelKept(), n.labelNotRescrapable(),
        n.labelRescraped(true, false), n.labelRescraped(false, true), n.labelRescraped(false, false),
    )

    @Test fun everyLineFits() {
        for (notice in problems + flashes + news) {
            assertTrue(notice.title, notice.title.isNotEmpty() && notice.title.length <= ShellNotices.LINE)
            assertTrue(notice.hint, notice.hint.length <= ShellNotices.LINE)
        }
    }

    @Test fun kinds() {
        problems.forEach { assertEquals(it.title, NoticeKind.PROBLEM, it.kind) }
        news.forEach { assertEquals(it.title, NoticeKind.NOTICE, it.kind) }
        flashes.forEach {
            assertEquals(it.title, NoticeKind.FLASH, it.kind)
            assertTrue(it.title, it.title.length <= 32 && it.hint.isEmpty())
        }
    }

    @Test fun aLongNameIsCutNotTheSentence() {
        assertTrue(n.folderAdded(name).title.endsWith("… added"))
        assertTrue(n.folderRemoved(name).title.endsWith("… removed"))
        assertTrue(n.downloadFailed(name).title.startsWith("Couldn't download A very"))
        assertEquals("ROMs added", n.folderAdded("ROMs").title)
        assertEquals("ROM folder access expired", n.folderAccessExpired("ROM folder").title)
    }

    @Test fun counts() {
        assertEquals("1 game ready", n.gamesReady(1).title)
        assertEquals("Redoing 1 label", n.redoingLabels(1, 0).title)
        assertEquals("", n.redoingLabels(3, 0).hint)
        assertEquals("Keeping your 2 picks", n.redoingLabels(3, 2).hint)
        assertEquals("Saves were already in the folder", n.savesAlreadyCopied("save").title)
    }
}
